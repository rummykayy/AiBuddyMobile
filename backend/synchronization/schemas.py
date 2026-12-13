"""Pydantic schemas for memory synchronization and delta change feeds."""

from __future__ import annotations

from datetime import datetime
from typing import Any, Literal, Optional

from pydantic import BaseModel, Field

MemoryCategory = Literal[
    "SESSION",
    "SHORT_TERM",
    "LONG_TERM",
    "USER_PREFERENCE",
    "ROBOT_CONFIG",
]


class MemorySyncMutation(BaseModel):
    mutation_id: Optional[str] = Field(default=None, max_length=128)
    memory_id: str = Field(min_length=1, max_length=64)
    robot_id: Optional[str] = Field(default=None, max_length=36)
    category: MemoryCategory = "LONG_TERM"
    content: str = Field(default="", max_length=32768)
    summary: Optional[str] = Field(default=None, max_length=4096)
    metadata: dict[str, Any] = Field(default_factory=dict)
    importance: int = Field(default=1, ge=0, le=10)
    version: int = Field(default=1, ge=1)
    updated_at: Optional[datetime] = None
    deleted_at: Optional[datetime] = None


class MemorySyncRequest(BaseModel):
    mutations: list[MemorySyncMutation] = Field(default_factory=list, max_length=200)


class MemoryItemOut(BaseModel):
    memory_id: str
    account_id: str
    robot_id: Optional[str] = None
    category: str
    content: str
    summary: Optional[str] = None
    metadata: dict[str, Any] = Field(default_factory=dict)
    importance: int
    version: int
    sync_revision: int
    created_at: datetime
    updated_at: datetime
    deleted_at: Optional[datetime] = None


class MemorySyncItemResult(BaseModel):
    memory_id: str
    mutation_id: Optional[str] = None
    status: Literal["applied", "deleted", "idempotent_replay", "conflict"]
    record: MemoryItemOut


class MemorySyncResponse(BaseModel):
    applied: list[MemorySyncItemResult]
    conflicts: list[MemorySyncItemResult]
    latest_revision: int
    server_time: datetime


class MemoryChangesResponse(BaseModel):
    changes: list[MemoryItemOut]
    next_revision: int
    has_more: bool
    server_time: datetime
