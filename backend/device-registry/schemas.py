"""Pydantic schemas for robot and mobile device registration."""

from __future__ import annotations

from datetime import datetime
from typing import Optional

from pydantic import BaseModel, Field


class PairRobotRequest(BaseModel):
    robot_uid: str = Field(min_length=3, max_length=128)
    name: str = Field(min_length=1, max_length=120)
    firmware_version: str = Field(default="1.0.0", max_length=64)
    pairing_proof: str = Field(min_length=8, max_length=256)


class RobotOut(BaseModel):
    robot_id: str
    account_id: str
    robot_uid: str
    name: str
    firmware_version: str
    is_active: bool
    paired_at: datetime
    last_seen_at: datetime


class RegisterMobileDeviceRequest(BaseModel):
    device_uid: str = Field(min_length=3, max_length=128)
    platform: str = Field(default="android", max_length=32)
    ram_mb: int = Field(default=6144, ge=512, le=131072)
    app_version: str = Field(default="0.1.0", max_length=32)


class MobileDeviceOut(BaseModel):
    device_id: str
    account_id: str
    device_uid: str
    platform: str
    ram_mb: int
    app_version: str
    last_seen_at: datetime
