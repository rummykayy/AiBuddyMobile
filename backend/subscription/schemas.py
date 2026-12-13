"""Pydantic schemas for subscription endpoints."""

from __future__ import annotations

from datetime import datetime
from typing import Literal

from pydantic import BaseModel

SubscriptionTier = Literal["local_free", "memory_plus", "cloud_pro"]


class SubscriptionOut(BaseModel):
    account_id: str
    tier: SubscriptionTier
    status: str
    monthly_gemini_seconds_limit: int
    monthly_gemini_requests_limit: int
    current_period_start: datetime
    current_period_end: datetime


class UpdateSubscriptionPlanRequest(BaseModel):
    tier: SubscriptionTier
