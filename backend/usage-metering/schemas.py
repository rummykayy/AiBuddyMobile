"""Pydantic schemas for Cloud AI session tokens and Gemini usage metering."""

from __future__ import annotations

from datetime import datetime
from typing import Optional

from pydantic import BaseModel, Field


class CloudAiSessionTokenRequest(BaseModel):
    robot_id: str = Field(min_length=1, max_length=36)
    consent_confirmed: bool = False
    requested_ttl_seconds: Optional[int] = Field(default=None, ge=30, le=900)


class CloudAiSessionTokenResponse(BaseModel):
    session_id: str
    session_token: str
    expires_at: datetime
    ttl_seconds: int
    provider: str = "gemini_live"
    relay_url: str
    gemini_configured: bool
    quota_remaining_seconds: int
    quota_remaining_requests: int


class RecordUsageEventRequest(BaseModel):
    robot_id: str = Field(min_length=1, max_length=36)
    session_id: str = Field(min_length=1, max_length=64)
    duration_seconds: int = Field(ge=0, le=86400)
    request_count: int = Field(default=1, ge=0, le=1000)
    audio_input_bytes: int = Field(default=0, ge=0)
    audio_output_bytes: int = Field(default=0, ge=0)
    idempotency_key: str = Field(min_length=1, max_length=128)


class UsageEventOut(BaseModel):
    event_id: str
    account_id: str
    robot_id: str
    provider: str
    session_id: str
    duration_seconds: int
    request_count: int
    audio_input_bytes: int
    audio_output_bytes: int
    idempotency_key: str
    recorded_at: datetime
    idempotent_replay: bool = False


class RobotUsageBreakdown(BaseModel):
    robot_id: str
    duration_seconds: int
    request_count: int
    audio_input_bytes: int
    audio_output_bytes: int


class UsageSummaryResponse(BaseModel):
    account_id: str
    tier: str
    period_start: datetime
    period_end: datetime
    total_duration_seconds: int
    total_requests: int
    total_audio_input_bytes: int
    total_audio_output_bytes: int
    quota_limit_seconds: int
    quota_limit_requests: int
    remaining_seconds: int
    remaining_requests: int
    by_robot: list[RobotUsageBreakdown]
