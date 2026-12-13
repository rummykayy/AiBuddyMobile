"""Memory API routes (/api/v1/memory/*)."""

from __future__ import annotations

from datetime import datetime
from typing import Optional

from fastapi import APIRouter, Depends, Query, Request, status
from sqlalchemy.ext.asyncio import AsyncSession

from core.database import get_db
from core.models import Account
from core.module_loader import load_hyphen_submodule
from identity.dependencies import get_current_account
from synchronization.engine import apply_sync_batch, fetch_memory_changes
from synchronization.schemas import (
    MemoryChangesResponse,
    MemoryItemOut,
    MemorySyncRequest,
    MemorySyncResponse,
)

schemas = load_hyphen_submodule("memory-service", "schemas")
service = load_hyphen_submodule("memory-service", "service")

router = APIRouter(prefix="/api/v1/memory", tags=["memory"])


@router.post("/sync", response_model=MemorySyncResponse)
async def sync_memories(
    payload: MemorySyncRequest,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> MemorySyncResponse:
    ip = request.client.host if request.client else None
    return await apply_sync_batch(
        db,
        account_id=current_account.id,
        mutations=payload.mutations,
        ip_address=ip,
    )


@router.get("/changes", response_model=MemoryChangesResponse)
async def get_memory_changes(
    since_revision: Optional[int] = Query(default=None, ge=0),
    since: Optional[datetime] = Query(default=None),
    robot_id: Optional[str] = Query(default=None),
    limit: int = Query(default=100, ge=1, le=500),
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> MemoryChangesResponse:
    return await fetch_memory_changes(
        db,
        account_id=current_account.id,
        since_revision=since_revision,
        since=since,
        robot_id=robot_id,
        limit=limit,
    )


@router.get("", response_model=list[MemoryItemOut])
async def list_memories_endpoint(
    robot_id: Optional[str] = Query(default=None),
    category: Optional[str] = Query(default=None),
    include_deleted: bool = Query(default=False),
    limit: int = Query(default=100, ge=1, le=500),
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> list[MemoryItemOut]:
    return await service.list_memories(
        db,
        account_id=current_account.id,
        robot_id=robot_id,
        category=category,
        include_deleted=include_deleted,
        limit=limit,
    )


@router.post("", response_model=MemoryItemOut, status_code=status.HTTP_201_CREATED)
async def create_memory_endpoint(
    payload: schemas.CreateMemoryRequest,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> MemoryItemOut:
    ip = request.client.host if request.client else None
    return await service.create_memory(
        db,
        account_id=current_account.id,
        memory_id=payload.memory_id,
        robot_id=payload.robot_id,
        category=payload.category,
        content=payload.content,
        summary=payload.summary,
        metadata=payload.metadata,
        importance=payload.importance,
        ip_address=ip,
    )


@router.get("/{memory_id}", response_model=MemoryItemOut)
async def get_memory_endpoint(
    memory_id: str,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> MemoryItemOut:
    ip = request.client.host if request.client else None
    return await service.get_memory(
        db,
        account_id=current_account.id,
        memory_id=memory_id,
        ip_address=ip,
    )


@router.put("/{memory_id}", response_model=MemoryItemOut)
async def update_memory_endpoint(
    memory_id: str,
    payload: schemas.UpdateMemoryRequest,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> MemoryItemOut:
    ip = request.client.host if request.client else None
    return await service.update_memory(
        db,
        account_id=current_account.id,
        memory_id=memory_id,
        content=payload.content,
        summary=payload.summary,
        metadata=payload.metadata,
        importance=payload.importance,
        expected_version=payload.expected_version,
        ip_address=ip,
    )


@router.delete("/{memory_id}", response_model=MemoryItemOut)
async def delete_memory_endpoint(
    memory_id: str,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> MemoryItemOut:
    ip = request.client.host if request.client else None
    return await service.delete_memory(
        db,
        account_id=current_account.id,
        memory_id=memory_id,
        ip_address=ip,
    )
