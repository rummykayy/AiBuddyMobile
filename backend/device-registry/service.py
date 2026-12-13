"""Robot and mobile device registry service with per-account isolation."""

from __future__ import annotations

from datetime import datetime, timezone
from typing import Optional

from fastapi import HTTPException, status
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from core.audit import record_audit_event
from core.config import get_settings
from core.models import MobileDevice, RobotDevice
from core.security import hash_token


async def require_owned_robot(
    db: AsyncSession,
    *,
    account_id: str,
    robot_id: str,
    ip_address: Optional[str] = None,
) -> RobotDevice:
    result = await db.execute(select(RobotDevice).where(RobotDevice.id == robot_id))
    robot = result.scalar_one_or_none()
    if robot is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Robot not found")
    if robot.account_id != account_id:
        await record_audit_event(
            db,
            account_id=account_id,
            robot_id=robot_id,
            action="robot.access_denied",
            resource_type="robot",
            resource_id=robot_id,
            outcome="deny",
            ip_address=ip_address,
        )
        await db.commit()
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Robot belongs to another account")
    if not robot.is_active:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Robot is unpaired")
    return robot


async def pair_robot(
    db: AsyncSession,
    *,
    account_id: str,
    robot_uid: str,
    name: str,
    firmware_version: str,
    pairing_proof: str,
    ip_address: Optional[str] = None,
) -> RobotDevice:
    settings = get_settings()
    now = datetime.now(timezone.utc)

    existing_res = await db.execute(select(RobotDevice).where(RobotDevice.robot_uid == robot_uid))
    existing = existing_res.scalar_one_or_none()

    if existing is not None:
        if existing.is_active and existing.account_id != account_id:
            await record_audit_event(
                db,
                account_id=account_id,
                robot_id=existing.id,
                action="robot.pair_conflict",
                resource_type="robot",
                resource_id=robot_uid,
                outcome="deny",
                ip_address=ip_address,
            )
            await db.commit()
            raise HTTPException(
                status_code=status.HTTP_409_CONFLICT,
                detail="Robot UID is actively paired to another account",
            )
        if existing.account_id == account_id and existing.is_active:
            existing.name = name
            existing.firmware_version = firmware_version
            existing.pairing_key_hash = hash_token(pairing_proof)
            existing.last_seen_at = now
            await db.commit()
            await db.refresh(existing)
            return existing

    active_count_res = await db.execute(
        select(func.count())
        .select_from(RobotDevice)
        .where(RobotDevice.account_id == account_id, RobotDevice.is_active.is_(True))
    )
    active_count = active_count_res.scalar_one()
    if active_count >= settings.max_paired_robots_per_account:
        raise HTTPException(
            status_code=status.HTTP_409_CONFLICT,
            detail=f"Maximum of {settings.max_paired_robots_per_account} paired robots reached",
        )

    if existing is not None:
        existing.account_id = account_id
        existing.name = name
        existing.firmware_version = firmware_version
        existing.pairing_key_hash = hash_token(pairing_proof)
        existing.is_active = True
        existing.paired_at = now
        existing.last_seen_at = now
        robot = existing
    else:
        robot = RobotDevice(
            account_id=account_id,
            robot_uid=robot_uid,
            name=name,
            firmware_version=firmware_version,
            pairing_key_hash=hash_token(pairing_proof),
            is_active=True,
            paired_at=now,
            last_seen_at=now,
        )
        db.add(robot)

    await db.flush()
    await record_audit_event(
        db,
        account_id=account_id,
        robot_id=robot.id,
        action="robot.pair",
        resource_type="robot",
        resource_id=robot.id,
        outcome="allow",
        ip_address=ip_address,
        metadata={"robot_uid": robot_uid},
    )
    await db.commit()
    await db.refresh(robot)
    return robot


async def list_robots(db: AsyncSession, *, account_id: str) -> list[RobotDevice]:
    result = await db.execute(
        select(RobotDevice)
        .where(RobotDevice.account_id == account_id, RobotDevice.is_active.is_(True))
        .order_by(RobotDevice.paired_at.asc())
    )
    return list(result.scalars().all())


async def unpair_robot(
    db: AsyncSession,
    *,
    account_id: str,
    robot_id: str,
    ip_address: Optional[str] = None,
) -> None:
    robot = await require_owned_robot(db, account_id=account_id, robot_id=robot_id, ip_address=ip_address)
    robot.is_active = False
    await record_audit_event(
        db,
        account_id=account_id,
        robot_id=robot.id,
        action="robot.unpair",
        resource_type="robot",
        resource_id=robot.id,
        outcome="allow",
        ip_address=ip_address,
    )
    await db.commit()


async def register_mobile_device(
    db: AsyncSession,
    *,
    account_id: str,
    device_uid: str,
    platform: str,
    ram_mb: int,
    app_version: str,
) -> MobileDevice:
    now = datetime.now(timezone.utc)
    res = await db.execute(
        select(MobileDevice).where(
            MobileDevice.account_id == account_id,
            MobileDevice.device_uid == device_uid,
        )
    )
    device = res.scalar_one_or_none()
    if device is None:
        device = MobileDevice(
            account_id=account_id,
            device_uid=device_uid,
            platform=platform,
            ram_mb=ram_mb,
            app_version=app_version,
            last_seen_at=now,
        )
        db.add(device)
    else:
        device.platform = platform
        device.ram_mb = ram_mb
        device.app_version = app_version
        device.last_seen_at = now
    await db.commit()
    await db.refresh(device)
    return device
