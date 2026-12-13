"""Cloud AI session token and usage metering routes."""

from __future__ import annotations

from typing import Optional

from fastapi import APIRouter, Depends, Query, Request, status
from sqlalchemy.ext.asyncio import AsyncSession

from core.database import get_db
from core.models import Account
from core.module_loader import load_hyphen_submodule
from identity.dependencies import get_current_account

schemas = load_hyphen_submodule("usage-metering", "schemas")
service = load_hyphen_submodule("usage-metering", "service")

router = APIRouter(prefix="/api/v1", tags=["usage-metering"])


@router.post("/cloud-ai/session-token", response_model=schemas.CloudAiSessionTokenResponse)
async def create_cloud_ai_session_token(
    payload: schemas.CloudAiSessionTokenRequest,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    ip = request.client.host if request.client else None
    return await service.issue_cloud_ai_session_token(
        db,
        account_id=current_account.id,
        robot_id=payload.robot_id,
        consent_confirmed=payload.consent_confirmed,
        requested_ttl_seconds=payload.requested_ttl_seconds,
        ip_address=ip,
    )


@router.post("/usage/events", response_model=schemas.UsageEventOut, status_code=status.HTTP_201_CREATED)
async def post_usage_event(
    payload: schemas.RecordUsageEventRequest,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    ip = request.client.host if request.client else None
    return await service.record_usage_event(
        db,
        account_id=current_account.id,
        payload=payload,
        ip_address=ip,
    )


@router.post("/usage/gemini", response_model=schemas.UsageEventOut, status_code=status.HTTP_201_CREATED)
async def post_gemini_usage_alias(
    payload: schemas.RecordUsageEventRequest,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    ip = request.client.host if request.client else None
    return await service.record_usage_event(
        db,
        account_id=current_account.id,
        payload=payload,
        ip_address=ip,
    )


@router.get("/usage/summary", response_model=schemas.UsageSummaryResponse)
async def get_usage_summary_endpoint(
    robot_id: Optional[str] = Query(default=None),
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    return await service.get_usage_summary(
        db,
        account_id=current_account.id,
        robot_id=robot_id,
    )


@router.get("/usage/history", response_model=list[schemas.UsageEventOut])
async def get_usage_history_endpoint(
    robot_id: Optional[str] = Query(default=None),
    limit: int = Query(default=100, ge=1, le=500),
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    return await service.list_usage_history(
        db,
        account_id=current_account.id,
        robot_id=robot_id,
        limit=limit,
    )
