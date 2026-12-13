"""Subscription API routes."""

from __future__ import annotations

from fastapi import APIRouter, Depends, HTTPException, status
from sqlalchemy.ext.asyncio import AsyncSession

from core.database import get_db
from core.models import Account
from identity.dependencies import get_current_account
from subscription.schemas import SubscriptionOut, UpdateSubscriptionPlanRequest
from subscription.service import get_or_create_subscription, update_subscription_tier

router = APIRouter(prefix="/api/v1/subscriptions", tags=["subscription"])


@router.get("/current", response_model=SubscriptionOut)
async def get_current_subscription(
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> SubscriptionOut:
    sub = await get_or_create_subscription(db, current_account.id)
    await db.commit()
    return SubscriptionOut(
        account_id=sub.account_id,
        tier=sub.tier,  # type: ignore[arg-type]
        status=sub.status,
        monthly_gemini_seconds_limit=sub.monthly_gemini_seconds_limit,
        monthly_gemini_requests_limit=sub.monthly_gemini_requests_limit,
        current_period_start=sub.current_period_start,
        current_period_end=sub.current_period_end,
    )


@router.post("/plan", response_model=SubscriptionOut)
async def change_subscription_plan(
    payload: UpdateSubscriptionPlanRequest,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> SubscriptionOut:
    try:
        sub = await update_subscription_tier(db, current_account.id, payload.tier)
    except ValueError as exc:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc)) from exc
    return SubscriptionOut(
        account_id=sub.account_id,
        tier=sub.tier,  # type: ignore[arg-type]
        status=sub.status,
        monthly_gemini_seconds_limit=sub.monthly_gemini_seconds_limit,
        monthly_gemini_requests_limit=sub.monthly_gemini_requests_limit,
        current_period_start=sub.current_period_start,
        current_period_end=sub.current_period_end,
    )
