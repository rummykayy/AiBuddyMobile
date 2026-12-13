"""Model catalogue API routes (/api/v1/models/*)."""

from __future__ import annotations

from typing import Optional

from fastapi import APIRouter, Depends, Query, Request, status
from sqlalchemy.ext.asyncio import AsyncSession

from core.database import get_db
from core.models import Account
from core.module_loader import load_hyphen_submodule
from identity.dependencies import get_current_account, require_admin_secret

schemas = load_hyphen_submodule("model-catalogue", "schemas")
service = load_hyphen_submodule("model-catalogue", "service")

router = APIRouter(prefix="/api/v1/models", tags=["model-catalogue"])


@router.get("/catalogue", response_model=schemas.ModelCatalogueResponse)
async def get_model_catalogue(
    ram_gb: Optional[int] = Query(default=None, ge=1, le=128),
    format: Optional[str] = Query(default=None),
    active_only: bool = Query(default=True),
    db: AsyncSession = Depends(get_db),
):
    return await service.list_catalogue(
        db,
        ram_gb=ram_gb,
        format_filter=format,
        active_only=active_only,
    )


@router.post(
    "/catalogue",
    response_model=schemas.ModelCatalogueItemOut,
    status_code=status.HTTP_201_CREATED,
    dependencies=[Depends(require_admin_secret)],
)
async def publish_model(
    payload: schemas.PublishModelRequest,
    db: AsyncSession = Depends(get_db),
):
    return await service.publish_model_entry(db, payload)


@router.get("/{model_id}/download-url", response_model=schemas.ModelDownloadUrlResponse)
async def get_model_download_url(
    model_id: str,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    ip = request.client.host if request.client else None
    return await service.create_download_url(
        db,
        account_id=current_account.id,
        model_id=model_id,
        ip_address=ip,
    )
