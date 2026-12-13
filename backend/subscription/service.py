"""Subscription tier definitions, entitlements, and billing period helpers."""

from __future__ import annotations

from datetime import datetime, timedelta, timezone

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from core.audit import record_audit_event
from core.models import AccountSubscription

PLAN_QUOTAS: dict[str, tuple[int, int]] = {
    # tier: (monthly_gemini_seconds_limit, monthly_gemini_requests_limit)
    "local_free": (0, 0),
    "memory_plus": (300, 60),
    "cloud_pro": (7200, 2000),
}


def _default_period() -> tuple[datetime, datetime]:
    start = datetime.now(timezone.utc)
    return start, start + timedelta(days=30)


async def get_or_create_subscription(db: AsyncSession, account_id: str) -> AccountSubscription:
    result = await db.execute(
        select(AccountSubscription).where(AccountSubscription.account_id == account_id)
    )
    sub = result.scalar_one_or_none()
    if sub is not None:
        return sub

    start, end = _default_period()
    sec_limit, req_limit = PLAN_QUOTAS["local_free"]
    sub = AccountSubscription(
        account_id=account_id,
        tier="local_free",
        status="active",
        monthly_gemini_seconds_limit=sec_limit,
        monthly_gemini_requests_limit=req_limit,
        current_period_start=start,
        current_period_end=end,
    )
    db.add(sub)
    await db.flush()
    return sub


async def update_subscription_tier(
    db: AsyncSession,
    account_id: str,
    tier: str,
) -> AccountSubscription:
    if tier not in PLAN_QUOTAS:
        raise ValueError(f"Unsupported subscription tier: {tier}")
    sub = await get_or_create_subscription(db, account_id)
    sec_limit, req_limit = PLAN_QUOTAS[tier]
    sub.tier = tier
    sub.status = "active"
    sub.monthly_gemini_seconds_limit = sec_limit
    sub.monthly_gemini_requests_limit = req_limit
    start, end = _default_period()
    sub.current_period_start = start
    sub.current_period_end = end
    await record_audit_event(
        db,
        account_id=account_id,
        action="subscription.updated",
        resource_type="subscription",
        resource_id=sub.id,
        outcome="allow",
        metadata={"tier": tier},
    )
    await db.commit()
    await db.refresh(sub)
    return sub
