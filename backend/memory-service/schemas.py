"""Pydantic schemas for direct memory CRUD endpoints."""

from __future__ import annotations

from typing import Any, Optional

from pydantic import BaseModel, Field

from synchronization.schemas import MemoryCategory


class CreateMemoryRequest(BaseModel):
    memory_id: Optional[str] = Field(default=None, max_length=64)
    robot_id: Optional[str] = Field(default=None, max_length=36)
    category: MemoryCategory = "LONG_TERM"
    content: str = Field(min_length=1, max_length=32768)
    summary: Optional[str] = Field(default=None, max_length=4096)
    metadata: dict[str, Any] = Field(default_factory=dict)
    importance: int = Field(default=1, ge=0, le=10)


class UpdateMemoryRequest(BaseModel):
    content: Optional[str] = Field(default=None, max_length=32768)
    summary: Optional[str] = Field(default=None, max_length=4096)
    metadata: Optional[dict[str, Any]] = None
    importance: Optional[int] = Field(default=None, ge=0, le=10)
    expected_version: Optional[int] = Field(default=None, ge=1)
