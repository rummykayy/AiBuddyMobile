"""Memory service enforcing strict account_id and robot_id isolation."""

from __future__ import annotations

import uuid
from datetime import datetime, timezone
from typing import Optional

from fastapi import HTTPException, status
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from core.audit import record_audit_event
from core.models import MemoryRecord
from core.module_loader import load_hyphen_submodule
from synchronization.engine import next_sync_revision, to_memory_out
from synchronization.schemas import MemoryItemOut

device_service = load_hyphen_submodule("device-registry", "service")


async def list_memories(
    db: AsyncSession,
    *,
    account_id: str,
    robot_id: Optional[str] = None,
    category: Optional[str] = None,
    include_deleted: bool = False,
    limit: int = 100,
) -> list[MemoryItemOut]:
    if robot_id:
        await device_service.require_owned_robot(db, account_id=account_id, robot_id=robot_id)

    stmt = select(MemoryRecord).where(MemoryRecord.account_id == account_id)
    if robot_id is not None:
        stmt = stmt.where(MemoryRecord.robot_id == robot_id)
    if category is not None:
        stmt = stmt.where(MemoryRecord.category == category)
    if not include_deleted:
        stmt = stmt.where(MemoryRecord.deleted_at.is_(None))
    stmt = stmt.order_by(MemoryRecord.updated_at.desc()).limit(limit)

    res = await db.execute(stmt)
    return [to_memory_out(r) for r in res.scalars().all()]


async def _get_owned_memory_record(
    db: AsyncSession,
    *,
    account_id: str,
    memory_id: str,
    ip_address: Optional[str] = None,
) -> MemoryRecord:
    res = await db.execute(select(MemoryRecord).where(MemoryRecord.memory_id == memory_id))
    record = res.scalar_one_or_none()
    if record is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Memory not found")
    if record.account_id != account_id:
        await record_audit_event(
            db,
            account_id=account_id,
            robot_id=record.robot_id,
            action="memory.cross_account_access_denied",
            resource_type="memory",
            resource_id=memory_id,
            outcome="deny",
            ip_address=ip_address,
        )
        await db.commit()
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Memory belongs to another account")
    return record


async def get_memory(
    db: AsyncSession,
    *,
    account_id: str,
    memory_id: str,
    ip_address: Optional[str] = None,
) -> MemoryItemOut:
    record = await _get_owned_memory_record(
        db,
        account_id=account_id,
        memory_id=memory_id,
        ip_address=ip_address,
    )
    if record.deleted_at is not None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Memory deleted")
    return to_memory_out(record)


async def create_memory(
    db: AsyncSession,
    *,
    account_id: str,
    memory_id: Optional[str],
    robot_id: Optional[str],
    category: str,
    content: str,
    summary: Optional[str],
    metadata: dict,
    importance: int,
    ip_address: Optional[str] = None,
) -> MemoryItemOut:
    if robot_id:
        await device_service.require_owned_robot(
            db, account_id=account_id, robot_id=robot_id, ip_address=ip_address
        )

    mem_id = memory_id or str(uuid.uuid4())
    existing_res = await db.execute(select(MemoryRecord).where(MemoryRecord.memory_id == mem_id))
    existing = existing_res.scalar_one_or_none()
    if existing is not None:
        if existing.account_id != account_id:
            await record_audit_event(
                db,
                account_id=account_id,
                action="memory.cross_account_write_denied",
                resource_type="memory",
                resource_id=mem_id,
                outcome="deny",
                ip_address=ip_address,
            )
            await db.commit()
            raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Memory ID belongs to another account")
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail="Memory ID already exists")

    now = datetime.now(timezone.utc)
    rev = await next_sync_revision(db, account_id)
    record = MemoryRecord(
        memory_id=mem_id,
        account_id=account_id,
        robot_id=robot_id,
        category=category,
        content=content,
        summary=summary,
        metadata_json=metadata,
        importance=importance,
        version=1,
        sync_revision=rev,
        created_at=now,
        updated_at=now,
        deleted_at=None,
    )
    db.add(record)
    await db.commit()
    await db.refresh(record)
    return to_memory_out(record)


async def update_memory(
    db: AsyncSession,
    *,
    account_id: str,
    memory_id: str,
    content: Optional[str],
    summary: Optional[str],
    metadata: Optional[dict],
    importance: Optional[int],
    expected_version: Optional[int],
    ip_address: Optional[str] = None,
) -> MemoryItemOut:
    record = await _get_owned_memory_record(
        db, account_id=account_id, memory_id=memory_id, ip_address=ip_address
    )
    if record.deleted_at is not None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Memory deleted")
    if expected_version is not None and expected_version != record.version:
        raise HTTPException(
            status_code=status.HTTP_409_CONFLICT,
            detail=f"Version conflict: server={record.version}, expected={expected_version}",
        )

    if content is not None:
        record.content = content
    if summary is not None:
        record.summary = summary
    if metadata is not None:
        record.metadata_json = metadata
    if importance is not None:
        record.importance = importance

    record.version += 1
    record.sync_revision = await next_sync_revision(db, account_id)
    record.updated_at = datetime.now(timezone.utc)
    await db.commit()
    await db.refresh(record)
    return to_memory_out(record)


async def delete_memory(
    db: AsyncSession,
    *,
    account_id: str,
    memory_id: str,
    ip_address: Optional[str] = None,
) -> MemoryItemOut:
    record = await _get_owned_memory_record(
        db, account_id=account_id, memory_id=memory_id, ip_address=ip_address
    )
    now = datetime.now(timezone.utc)
    if record.deleted_at is None:
        record.deleted_at = now
        record.content = ""
        record.summary = None
        record.version += 1
        record.sync_revision = await next_sync_revision(db, account_id)
        record.updated_at = now
        await record_audit_event(
            db,
            account_id=account_id,
            robot_id=record.robot_id,
            action="memory.delete",
            resource_type="memory",
            resource_id=memory_id,
            outcome="allow",
            ip_address=ip_address,
        )
        await db.commit()
        await db.refresh(record)
    return to_memory_out(record)
