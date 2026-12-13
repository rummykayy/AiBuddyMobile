"""Pydantic schemas for signed model catalogue and download URLs."""

from __future__ import annotations

from datetime import datetime
from typing import Optional

from pydantic import BaseModel, Field


class ModelCatalogueItemOut(BaseModel):
    model_id: str
    name: str
    version: str
    format: str
    ram_tier_gb: int
    min_ram_gb: int
    max_context_tokens: int
    size_bytes: int
    sha256: str
    signature_alg: str
    signature_b64: str
    public_key_id: str
    public_key_b64: Optional[str] = None
    canonical_manifest: str
    license_name: str
    is_active: bool
    download_endpoint: str


class ModelCatalogueResponse(BaseModel):
    models: list[ModelCatalogueItemOut]
    public_key_id: str
    public_key_b64: str


class ModelDownloadUrlResponse(BaseModel):
    model_id: str
    version: str
    download_url: str
    expires_at: datetime
    sha256: str
    size_bytes: int
    signature_alg: str
    signature_b64: str
    public_key_id: str
    public_key_b64: str
    canonical_manifest: str


class PublishModelRequest(BaseModel):
    model_id: str = Field(min_length=3, max_length=128)
    name: str = Field(min_length=2, max_length=160)
    version: str = Field(min_length=1, max_length=64)
    format: str = Field(default="gguf", max_length=32)
    ram_tier_gb: int = Field(ge=2, le=64)
    min_ram_gb: int = Field(ge=2, le=64)
    max_context_tokens: int = Field(ge=512, le=32768)
    size_bytes: int = Field(ge=1)
    sha256: str = Field(min_length=64, max_length=64)
    object_key: str = Field(min_length=3, max_length=256)
    signature_b64: Optional[str] = None
    license_name: str = Field(min_length=2, max_length=128)
    is_active: bool = True
