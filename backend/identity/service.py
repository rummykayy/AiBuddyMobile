"""Identity lifecycle: registration, login, JWT + refresh token rotation, deletion."""

from __future__ import annotations

import secrets
import uuid
from datetime import datetime, timedelta, timezone
from typing import Optional

from fastapi import HTTPException, status
from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession

from core.audit import record_audit_event
from core.config import get_settings
from core.models import Account, MemoryRecord, RefreshToken, RobotDevice
from core.security import create_access_token, hash_password, hash_token, verify_password
from monitoring.metrics import AUTH_EVENTS_TOTAL
from subscription.service import get_or_create_subscription


def _normalize_email(email: str) -> str:
    normalized = email.strip().lower()
    if "@" not in normalized or "." not in normalized.split("@", 1)[1]:
        raise HTTPException(status_code=status.HTTP_422_UNPROCESSABLE_ENTITY, detail="Invalid email format")
    return normalized


async def _issue_token_pair(
    db: AsyncSession,
    account: Account,
    device_id: Optional[str] = None,
    family_id: Optional[str] = None,
) -> tuple[str, str, int]:
    settings = get_settings()
    access_token, expires_in = create_access_token(
        account_id=account.id,
        role=account.role,
        device_id=device_id,
    )
    raw_refresh = secrets.token_urlsafe(48)
    refresh_record = RefreshToken(
        account_id=account.id,
        family_id=family_id or str(uuid.uuid4()),
        token_hash=hash_token(raw_refresh),
        device_id=device_id,
        expires_at=datetime.now(timezone.utc) + timedelta(seconds=settings.refresh_token_ttl_seconds),
    )
    db.add(refresh_record)
    return access_token, raw_refresh, expires_in


async def register_account(
    db: AsyncSession,
    *,
    email: str,
    password: str,
    display_name: str,
    device_id: Optional[str] = None,
    ip_address: Optional[str] = None,
) -> tuple[Account, str, str, int]:
    norm_email = _normalize_email(email)
    existing = await db.execute(select(Account).where(Account.email == norm_email))
    if existing.scalar_one_or_none() is not None:
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail="Email already registered")

    account = Account(
        email=norm_email,
        password_hash=hash_password(password),
        display_name=display_name.strip(),
        role="user",
        is_active=True,
    )
    db.add(account)
    await db.flush()
    await get_or_create_subscription(db, account.id)

    access_token, refresh_token, expires_in = await _issue_token_pair(db, account, device_id=device_id)
    await record_audit_event(
        db,
        account_id=account.id,
        action="auth.register",
        resource_type="account",
        resource_id=account.id,
        outcome="allow",
        ip_address=ip_address,
    )
    AUTH_EVENTS_TOTAL.labels(event="register", outcome="allow").inc()
    await db.commit()
    await db.refresh(account)
    return account, access_token, refresh_token, expires_in


async def login_account(
    db: AsyncSession,
    *,
    email: str,
    password: str,
    device_id: Optional[str] = None,
    ip_address: Optional[str] = None,
) -> tuple[Account, str, str, int]:
    norm_email = _normalize_email(email)
    result = await db.execute(select(Account).where(Account.email == norm_email))
    account = result.scalar_one_or_none()
    if account is None or not account.is_active or not verify_password(password, account.password_hash):
        await record_audit_event(
            db,
            account_id=account.id if account else None,
            action="auth.login",
            resource_type="account",
            resource_id=norm_email,
            outcome="deny",
            ip_address=ip_address,
        )
        AUTH_EVENTS_TOTAL.labels(event="login", outcome="deny").inc()
        await db.commit()
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid email or password")

    access_token, refresh_token, expires_in = await _issue_token_pair(db, account, device_id=device_id)
    await record_audit_event(
        db,
        account_id=account.id,
        action="auth.login",
        resource_type="account",
        resource_id=account.id,
        outcome="allow",
        ip_address=ip_address,
    )
    AUTH_EVENTS_TOTAL.labels(event="login", outcome="allow").inc()
    await db.commit()
    return account, access_token, refresh_token, expires_in


async def rotate_refresh_token(
    db: AsyncSession,
    *,
    raw_refresh_token: str,
    ip_address: Optional[str] = None,
) -> tuple[Account, str, str, int]:
    token_digest = hash_token(raw_refresh_token)
    result = await db.execute(select(RefreshToken).where(RefreshToken.token_hash == token_digest))
    stored = result.scalar_one_or_none()
    now = datetime.now(timezone.utc)

    if stored is None:
        AUTH_EVENTS_TOTAL.labels(event="refresh", outcome="deny").inc()
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid refresh token")

    # Reuse detection: if already revoked, revoke entire family immediately
    if stored.revoked_at is not None:
        await db.execute(
            update(RefreshToken)
            .where(RefreshToken.family_id == stored.family_id, RefreshToken.revoked_at.is_(None))
            .values(revoked_at=now)
        )
        await record_audit_event(
            db,
            account_id=stored.account_id,
            action="auth.refresh_reuse_detected",
            resource_type="refresh_token",
            resource_id=stored.family_id,
            outcome="deny",
            ip_address=ip_address,
        )
        AUTH_EVENTS_TOTAL.labels(event="refresh", outcome="reuse_detected").inc()
        await db.commit()
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Refresh token already revoked")

    expires_at = stored.expires_at
    if expires_at.tzinfo is None:
        expires_at = expires_at.replace(tzinfo=timezone.utc)
    if expires_at <= now:
        stored.revoked_at = now
        AUTH_EVENTS_TOTAL.labels(event="refresh", outcome="expired").inc()
        await db.commit()
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Refresh token expired")

    acc_res = await db.execute(select(Account).where(Account.id == stored.account_id))
    account = acc_res.scalar_one_or_none()
    if account is None or not account.is_active:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Account inactive")

    stored.revoked_at = now
    access_token, new_refresh, expires_in = await _issue_token_pair(
        db,
        account,
        device_id=stored.device_id,
        family_id=stored.family_id,
    )
    AUTH_EVENTS_TOTAL.labels(event="refresh", outcome="allow").inc()
    await db.commit()
    return account, access_token, new_refresh, expires_in


async def revoke_refresh_token(db: AsyncSession, raw_refresh_token: str) -> None:
    token_digest = hash_token(raw_refresh_token)
    now = datetime.now(timezone.utc)
    await db.execute(
        update(RefreshToken)
        .where(RefreshToken.token_hash == token_digest, RefreshToken.revoked_at.is_(None))
        .values(revoked_at=now)
    )
    await db.commit()


async def delete_account_and_data(
    db: AsyncSession,
    account: Account,
    ip_address: Optional[str] = None,
) -> None:
    now = datetime.now(timezone.utc)
    account.is_active = False
    account.updated_at = now

    await db.execute(
        update(RefreshToken)
        .where(RefreshToken.account_id == account.id, RefreshToken.revoked_at.is_(None))
        .values(revoked_at=now)
    )
    await db.execute(
        update(RobotDevice)
        .where(RobotDevice.account_id == account.id, RobotDevice.is_active.is_(True))
        .values(is_active=False)
    )
    await db.execute(
        update(MemoryRecord)
        .where(MemoryRecord.account_id == account.id, MemoryRecord.deleted_at.is_(None))
        .values(deleted_at=now, updated_at=now, content="", summary=None)
    )
    await record_audit_event(
        db,
        account_id=account.id,
        action="account.delete",
        resource_type="account",
        resource_id=account.id,
        outcome="allow",
        ip_address=ip_address,
    )
    await db.commit()
