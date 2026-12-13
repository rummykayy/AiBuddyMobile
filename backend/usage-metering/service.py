"""Gemini Live quota enforcement, session token issuance, and usage metering."""

from __future__ import annotations

import uuid
from datetime import datetime, timezone
from typing import Optional

from fastapi import HTTPException, status
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from core.audit import record_audit_event
from core.config import get_settings
from core.models import CloudSessionToken, UsageEvent
from core.module_loader import load_hyphen_submodule
from core.security import create_cloud_ai_session_jwt
from monitoring.metrics import (
    CLOUD_AI_TOKENS_ISSUED_TOTAL,
    GEMINI_USAGE_SECONDS_TOTAL,
)
from subscription.service import get_or_create_subscription

device_service = load_hyphen_submodule("device-registry", "service")
schemas = load_hyphen_submodule("usage-metering", "schemas")


async def _compute_period_usage(
    db: AsyncSession,
    *,
    account_id: str,
    period_start: datetime,
    period_end: datetime,
    robot_id: Optional[str] = None,
) -> tuple[int, int, int, int]:
    stmt = select(
        func.coalesce(func.sum(UsageEvent.duration_seconds), 0),
        func.coalesce(func.sum(UsageEvent.request_count), 0),
        func.coalesce(func.sum(UsageEvent.audio_input_bytes), 0),
        func.coalesce(func.sum(UsageEvent.audio_output_bytes), 0),
    ).where(
        UsageEvent.account_id == account_id,
        UsageEvent.recorded_at >= period_start,
        UsageEvent.recorded_at <= period_end,
    )
    if robot_id is not None:
        stmt = stmt.where(UsageEvent.robot_id == robot_id)

    res = await db.execute(stmt)
    dur, reqs, in_b, out_b = res.one()
    return int(dur), int(reqs), int(in_b), int(out_b)


async def issue_cloud_ai_session_token(
    db: AsyncSession,
    *,
    account_id: str,
    robot_id: str,
    consent_confirmed: bool,
    requested_ttl_seconds: Optional[int] = None,
    ip_address: Optional[str] = None,
):
    if not consent_confirmed:
        await record_audit_event(
            db,
            account_id=account_id,
            robot_id=robot_id,
            action="cloud_ai.token_denied_no_consent",
            resource_type="cloud_ai_session",
            outcome="deny",
            ip_address=ip_address,
        )
        await db.commit()
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Explicit customer consent is required before Cloud AI session activation",
        )

    await device_service.require_owned_robot(
        db, account_id=account_id, robot_id=robot_id, ip_address=ip_address
    )

    sub = await get_or_create_subscription(db, account_id)
    if sub.status != "active" or (
        sub.monthly_gemini_seconds_limit <= 0 and sub.monthly_gemini_requests_limit <= 0
    ):
        CLOUD_AI_TOKENS_ISSUED_TOTAL.labels(tier=sub.tier, outcome="no_entitlement").inc()
        await record_audit_event(
            db,
            account_id=account_id,
            robot_id=robot_id,
            action="cloud_ai.token_denied_tier",
            resource_type="cloud_ai_session",
            outcome="deny",
            ip_address=ip_address,
            metadata={"tier": sub.tier},
        )
        await db.commit()
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Active Cloud AI subscription tier required",
        )

    used_seconds, used_requests, _, _ = await _compute_period_usage(
        db,
        account_id=account_id,
        period_start=sub.current_period_start,
        period_end=sub.current_period_end,
    )
    remaining_seconds = max(0, sub.monthly_gemini_seconds_limit - used_seconds)
    remaining_requests = max(0, sub.monthly_gemini_requests_limit - used_requests)

    if remaining_seconds <= 0 or remaining_requests <= 0:
        CLOUD_AI_TOKENS_ISSUED_TOTAL.labels(tier=sub.tier, outcome="quota_exceeded").inc()
        await record_audit_event(
            db,
            account_id=account_id,
            robot_id=robot_id,
            action="cloud_ai.token_denied_quota",
            resource_type="cloud_ai_session",
            outcome="deny",
            ip_address=ip_address,
            metadata={
                "used_seconds": used_seconds,
                "used_requests": used_requests,
                "limit_seconds": sub.monthly_gemini_seconds_limit,
                "limit_requests": sub.monthly_gemini_requests_limit,
            },
        )
        await db.commit()
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail="Monthly Gemini Live usage quota exhausted",
        )

    settings = get_settings()
    ttl = min(
        requested_ttl_seconds or settings.cloud_ai_session_ttl_seconds,
        settings.cloud_ai_session_ttl_seconds,
        remaining_seconds,
    )
    ttl = max(30, ttl)
    session_id = str(uuid.uuid4())
    token, jti, expires_at = create_cloud_ai_session_jwt(
        account_id=account_id,
        robot_id=robot_id,
        session_id=session_id,
        ttl_seconds=ttl,
    )
    db.add(
        CloudSessionToken(
            account_id=account_id,
            robot_id=robot_id,
            token_jti=jti,
            expires_at=expires_at,
        )
    )
    CLOUD_AI_TOKENS_ISSUED_TOTAL.labels(tier=sub.tier, outcome="allow").inc()
    await record_audit_event(
        db,
        account_id=account_id,
        robot_id=robot_id,
        action="cloud_ai.token_issued",
        resource_type="cloud_ai_session",
        resource_id=session_id,
        outcome="allow",
        ip_address=ip_address,
        metadata={"ttl_seconds": ttl},
    )
    await db.commit()

    return schemas.CloudAiSessionTokenResponse(
        session_id=session_id,
        session_token=token,
        expires_at=expires_at,
        ttl_seconds=ttl,
        provider="gemini_live",
        relay_url=settings.cloud_ai_relay_url,
        gemini_configured=bool(settings.gemini_api_key),
        quota_remaining_seconds=remaining_seconds,
        quota_remaining_requests=remaining_requests,
    )


async def record_usage_event(
    db: AsyncSession,
    *,
    account_id: str,
    payload,
    ip_address: Optional[str] = None,
):
    await device_service.require_owned_robot(
        db, account_id=account_id, robot_id=payload.robot_id, ip_address=ip_address
    )

    existing_res = await db.execute(
        select(UsageEvent).where(
            UsageEvent.account_id == account_id,
            UsageEvent.idempotency_key == payload.idempotency_key,
        )
    )
    existing = existing_res.scalar_one_or_none()
    if existing is not None:
        return schemas.UsageEventOut(
            event_id=existing.id,
            account_id=existing.account_id,
            robot_id=existing.robot_id,
            provider=existing.provider,
            session_id=existing.session_id,
            duration_seconds=existing.duration_seconds,
            request_count=existing.request_count,
            audio_input_bytes=existing.audio_input_bytes,
            audio_output_bytes=existing.audio_output_bytes,
            idempotency_key=existing.idempotency_key,
            recorded_at=existing.recorded_at,
            idempotent_replay=True,
        )

    event = UsageEvent(
        account_id=account_id,
        robot_id=payload.robot_id,
        provider="gemini_live",
        session_id=payload.session_id,
        duration_seconds=payload.duration_seconds,
        request_count=payload.request_count,
        audio_input_bytes=payload.audio_input_bytes,
        audio_output_bytes=payload.audio_output_bytes,
        idempotency_key=payload.idempotency_key,
        recorded_at=datetime.now(timezone.utc),
    )
    db.add(event)
    if payload.duration_seconds > 0:
        GEMINI_USAGE_SECONDS_TOTAL.inc(payload.duration_seconds)
    await db.commit()
    await db.refresh(event)

    return schemas.UsageEventOut(
        event_id=event.id,
        account_id=event.account_id,
        robot_id=event.robot_id,
        provider=event.provider,
        session_id=event.session_id,
        duration_seconds=event.duration_seconds,
        request_count=event.request_count,
        audio_input_bytes=event.audio_input_bytes,
        audio_output_bytes=event.audio_output_bytes,
        idempotency_key=event.idempotency_key,
        recorded_at=event.recorded_at,
        idempotent_replay=False,
    )


async def get_usage_summary(
    db: AsyncSession,
    *,
    account_id: str,
    robot_id: Optional[str] = None,
):
    if robot_id is not None:
        await device_service.require_owned_robot(db, account_id=account_id, robot_id=robot_id)

    sub = await get_or_create_subscription(db, account_id)
    await db.commit()

    dur, reqs, in_b, out_b = await _compute_period_usage(
        db,
        account_id=account_id,
        period_start=sub.current_period_start,
        period_end=sub.current_period_end,
        robot_id=robot_id,
    )

    breakdown_stmt = (
        select(
            UsageEvent.robot_id,
            func.coalesce(func.sum(UsageEvent.duration_seconds), 0),
            func.coalesce(func.sum(UsageEvent.request_count), 0),
            func.coalesce(func.sum(UsageEvent.audio_input_bytes), 0),
            func.coalesce(func.sum(UsageEvent.audio_output_bytes), 0),
        )
        .where(
            UsageEvent.account_id == account_id,
            UsageEvent.recorded_at >= sub.current_period_start,
            UsageEvent.recorded_at <= sub.current_period_end,
        )
        .group_by(UsageEvent.robot_id)
    )
    if robot_id is not None:
        breakdown_stmt = breakdown_stmt.where(UsageEvent.robot_id == robot_id)

    b_res = await db.execute(breakdown_stmt)
    by_robot = [
        schemas.RobotUsageBreakdown(
            robot_id=r_id,
            duration_seconds=int(r_dur),
            request_count=int(r_req),
            audio_input_bytes=int(r_in),
            audio_output_bytes=int(r_out),
        )
        for r_id, r_dur, r_req, r_in, r_out in b_res.all()
    ]

    # Account-level remaining quota always reflects full account consumption
    if robot_id is not None:
        acct_dur, acct_reqs, _, _ = await _compute_period_usage(
            db,
            account_id=account_id,
            period_start=sub.current_period_start,
            period_end=sub.current_period_end,
        )
    else:
        acct_dur, acct_reqs = dur, reqs

    return schemas.UsageSummaryResponse(
        account_id=account_id,
        tier=sub.tier,
        period_start=sub.current_period_start,
        period_end=sub.current_period_end,
        total_duration_seconds=dur,
        total_requests=reqs,
        total_audio_input_bytes=in_b,
        total_audio_output_bytes=out_b,
        quota_limit_seconds=sub.monthly_gemini_seconds_limit,
        quota_limit_requests=sub.monthly_gemini_requests_limit,
        remaining_seconds=max(0, sub.monthly_gemini_seconds_limit - acct_dur),
        remaining_requests=max(0, sub.monthly_gemini_requests_limit - acct_reqs),
        by_robot=by_robot,
    )


async def list_usage_history(
    db: AsyncSession,
    *,
    account_id: str,
    robot_id: Optional[str] = None,
    limit: int = 100,
):
    if robot_id is not None:
        await device_service.require_owned_robot(db, account_id=account_id, robot_id=robot_id)

    stmt = select(UsageEvent).where(UsageEvent.account_id == account_id)
    if robot_id is not None:
        stmt = stmt.where(UsageEvent.robot_id == robot_id)
    stmt = stmt.order_by(UsageEvent.recorded_at.desc()).limit(limit)

    res = await db.execute(stmt)
    return [
        schemas.UsageEventOut(
            event_id=e.id,
            account_id=e.account_id,
            robot_id=e.robot_id,
            provider=e.provider,
            session_id=e.session_id,
            duration_seconds=e.duration_seconds,
            request_count=e.request_count,
            audio_input_bytes=e.audio_input_bytes,
            audio_output_bytes=e.audio_output_bytes,
            idempotency_key=e.idempotency_key,
            recorded_at=e.recorded_at,
            idempotent_replay=False,
        )
        for e in res.scalars().all()
    ]
