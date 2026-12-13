"""Idempotent memory sync engine with conflict resolution and tombstone propagation."""

from __future__ import annotations

from datetime import datetime, timezone
from typing import Optional

from fastapi import HTTPException, status
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from core.audit import record_audit_event
from core.models import MemoryMutationLog, MemoryRecord
from core.module_loader import load_hyphen_submodule
from monitoring.metrics import MEMORY_SYNC_OPERATIONS_TOTAL
from synchronization.schemas import (
    MemoryChangesResponse,
    MemoryItemOut,
    MemorySyncItemResult,
    MemorySyncMutation,
    MemorySyncResponse,
)

device_service = load_hyphen_submodule("device-registry", "service")


def _ensure_utc(dt: Optional[datetime]) -> datetime:
    if dt is None:
        return datetime.now(timezone.utc)
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def to_memory_out(record: MemoryRecord) -> MemoryItemOut:
    return MemoryItemOut(
        memory_id=record.memory_id,
        account_id=record.account_id,
        robot_id=record.robot_id,
        category=record.category,
        content=record.content,
        summary=record.summary,
        metadata=record.metadata_json or {},
        importance=record.importance,
        version=record.version,
        sync_revision=record.sync_revision,
        created_at=record.created_at,
        updated_at=record.updated_at,
        deleted_at=record.deleted_at,
    )


async def next_sync_revision(db: AsyncSession, account_id: str) -> int:
    res = await db.execute(
        select(func.coalesce(func.max(MemoryRecord.sync_revision), 0)).where(
            MemoryRecord.account_id == account_id
        )
    )
    return int(res.scalar_one()) + 1


async def apply_sync_batch(
    db: AsyncSession,
    *,
    account_id: str,
    mutations: list[MemorySyncMutation],
    ip_address: Optional[str] = None,
) -> MemorySyncResponse:
    applied: list[MemorySyncItemResult] = []
    conflicts: list[MemorySyncItemResult] = []
    now = datetime.now(timezone.utc)

    # Validate all referenced robot_ids upfront for strict tenant isolation
    checked_robots: set[str] = set()
    for item in mutations:
        if item.robot_id and item.robot_id not in checked_robots:
            await device_service.require_owned_robot(
                db,
                account_id=account_id,
                robot_id=item.robot_id,
                ip_address=ip_address,
            )
            checked_robots.add(item.robot_id)

    current_rev_res = await db.execute(
        select(func.coalesce(func.max(MemoryRecord.sync_revision), 0)).where(
            MemoryRecord.account_id == account_id
        )
    )
    revision_counter = int(current_rev_res.scalar_one())

    for item in mutations:
        if item.mutation_id:
            mut_res = await db.execute(
                select(MemoryMutationLog).where(
                    MemoryMutationLog.account_id == account_id,
                    MemoryMutationLog.mutation_id == item.mutation_id,
                )
            )
            existing_mut = mut_res.scalar_one_or_none()
            if existing_mut is not None:
                rec_res = await db.execute(
                    select(MemoryRecord).where(
                        MemoryRecord.memory_id == existing_mut.memory_id,
                        MemoryRecord.account_id == account_id,
                    )
                )
                existing_rec = rec_res.scalar_one_or_none()
                if existing_rec is not None:
                    MEMORY_SYNC_OPERATIONS_TOTAL.labels(outcome="idempotent_replay").inc()
                    applied.append(
                        MemorySyncItemResult(
                            memory_id=existing_rec.memory_id,
                            mutation_id=item.mutation_id,
                            status="idempotent_replay",
                            record=to_memory_out(existing_rec),
                        )
                    )
                    continue

        rec_res = await db.execute(
            select(MemoryRecord).where(MemoryRecord.memory_id == item.memory_id)
        )
        existing = rec_res.scalar_one_or_none()
        if existing is not None and existing.account_id != account_id:
            await record_audit_event(
                db,
                account_id=account_id,
                robot_id=item.robot_id,
                action="memory.cross_account_sync_denied",
                resource_type="memory",
                resource_id=item.memory_id,
                outcome="deny",
                ip_address=ip_address,
            )
            await db.commit()
            raise HTTPException(
                status_code=status.HTTP_403_FORBIDDEN,
                detail="Memory ID belongs to another account",
            )

        item_updated_at = _ensure_utc(item.updated_at)

        if existing is None:
            revision_counter += 1
            is_deleted = item.deleted_at is not None
            new_rec = MemoryRecord(
                memory_id=item.memory_id,
                account_id=account_id,
                robot_id=item.robot_id,
                category=item.category,
                content="" if is_deleted else item.content,
                summary=None if is_deleted else item.summary,
                metadata_json=item.metadata,
                importance=item.importance,
                version=max(1, item.version),
                sync_revision=revision_counter,
                last_mutation_id=item.mutation_id,
                created_at=now,
                updated_at=item_updated_at,
                deleted_at=_ensure_utc(item.deleted_at) if is_deleted else None,
            )
            db.add(new_rec)
            if item.mutation_id:
                db.add(
                    MemoryMutationLog(
                        account_id=account_id,
                        memory_id=new_rec.memory_id,
                        mutation_id=item.mutation_id,
                        resulting_version=new_rec.version,
                        resulting_sync_revision=new_rec.sync_revision,
                    )
                )
            outcome_status = "deleted" if is_deleted else "applied"
            MEMORY_SYNC_OPERATIONS_TOTAL.labels(outcome=outcome_status).inc()
            applied.append(
                MemorySyncItemResult(
                    memory_id=new_rec.memory_id,
                    mutation_id=item.mutation_id,
                    status=outcome_status,  # type: ignore[arg-type]
                    record=to_memory_out(new_rec),
                )
            )
            continue

        # Existing record owned by same account -> resolve version/timestamp
        existing_updated = _ensure_utc(existing.updated_at)
        client_wins = item.version > existing.version or (
            item.version == existing.version and item_updated_at >= existing_updated
        )

        if item.deleted_at is not None:
            if client_wins or existing.deleted_at is not None:
                revision_counter += 1
                existing.deleted_at = _ensure_utc(item.deleted_at)
                existing.content = ""
                existing.summary = None
                existing.version = max(existing.version + 1, item.version)
                existing.sync_revision = revision_counter
                existing.updated_at = max(now, item_updated_at)
                existing.last_mutation_id = item.mutation_id
                if item.mutation_id:
                    db.add(
                        MemoryMutationLog(
                            account_id=account_id,
                            memory_id=existing.memory_id,
                            mutation_id=item.mutation_id,
                            resulting_version=existing.version,
                            resulting_sync_revision=existing.sync_revision,
                        )
                    )
                MEMORY_SYNC_OPERATIONS_TOTAL.labels(outcome="deleted").inc()
                applied.append(
                    MemorySyncItemResult(
                        memory_id=existing.memory_id,
                        mutation_id=item.mutation_id,
                        status="deleted",
                        record=to_memory_out(existing),
                    )
                )
            else:
                MEMORY_SYNC_OPERATIONS_TOTAL.labels(outcome="conflict").inc()
                conflicts.append(
                    MemorySyncItemResult(
                        memory_id=existing.memory_id,
                        mutation_id=item.mutation_id,
                        status="conflict",
                        record=to_memory_out(existing),
                    )
                )
            continue

        # Upsert on existing record
        if existing.deleted_at is not None and item.version <= existing.version:
            MEMORY_SYNC_OPERATIONS_TOTAL.labels(outcome="conflict").inc()
            conflicts.append(
                MemorySyncItemResult(
                    memory_id=existing.memory_id,
                    mutation_id=item.mutation_id,
                    status="conflict",
                    record=to_memory_out(existing),
                )
            )
            continue

        if not client_wins:
            MEMORY_SYNC_OPERATIONS_TOTAL.labels(outcome="conflict").inc()
            conflicts.append(
                MemorySyncItemResult(
                    memory_id=existing.memory_id,
                    mutation_id=item.mutation_id,
                    status="conflict",
                    record=to_memory_out(existing),
                )
            )
            continue

        revision_counter += 1
        existing.robot_id = item.robot_id
        existing.category = item.category
        existing.content = item.content
        existing.summary = item.summary
        existing.metadata_json = item.metadata
        existing.importance = item.importance
        existing.version = max(existing.version + 1, item.version)
        existing.sync_revision = revision_counter
        existing.updated_at = max(now, item_updated_at)
        existing.deleted_at = None
        existing.last_mutation_id = item.mutation_id
        if item.mutation_id:
            db.add(
                MemoryMutationLog(
                    account_id=account_id,
                    memory_id=existing.memory_id,
                    mutation_id=item.mutation_id,
                    resulting_version=existing.version,
                    resulting_sync_revision=existing.sync_revision,
                )
            )
        MEMORY_SYNC_OPERATIONS_TOTAL.labels(outcome="applied").inc()
        applied.append(
            MemorySyncItemResult(
                memory_id=existing.memory_id,
                mutation_id=item.mutation_id,
                status="applied",
                record=to_memory_out(existing),
            )
        )

    await db.commit()
    return MemorySyncResponse(
        applied=applied,
        conflicts=conflicts,
        latest_revision=revision_counter,
        server_time=now,
    )


async def fetch_memory_changes(
    db: AsyncSession,
    *,
    account_id: str,
    since_revision: Optional[int] = None,
    since: Optional[datetime] = None,
    robot_id: Optional[str] = None,
    limit: int = 100,
) -> MemoryChangesResponse:
    if robot_id:
        await device_service.require_owned_robot(db, account_id=account_id, robot_id=robot_id)

    stmt = select(MemoryRecord).where(MemoryRecord.account_id == account_id)
    if robot_id is not None:
        stmt = stmt.where(MemoryRecord.robot_id == robot_id)
    if since_revision is not None:
        stmt = stmt.where(MemoryRecord.sync_revision > since_revision)
    elif since is not None:
        stmt = stmt.where(MemoryRecord.updated_at > _ensure_utc(since))

    stmt = stmt.order_by(MemoryRecord.sync_revision.asc()).limit(limit + 1)
    res = await db.execute(stmt)
    rows = list(res.scalars().all())
    has_more = len(rows) > limit
    page = rows[:limit]

    next_rev = since_revision or 0
    if page:
        next_rev = page[-1].sync_revision

    return MemoryChangesResponse(
        changes=[to_memory_out(r) for r in page],
        next_revision=next_rev,
        has_more=has_more,
        server_time=datetime.now(timezone.utc),
    )
