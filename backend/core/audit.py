"""Immutable audit logging for security-relevant Buddy Cloud operations."""

from __future__ import annotations

import logging
from typing import Any, Optional

from sqlalchemy.ext.asyncio import AsyncSession

from core.models import AuditLog

logger = logging.getLogger("buddy.audit")


async def record_audit_event(
    db: AsyncSession,
    *,
    action: str,
    resource_type: str,
    outcome: str,
    account_id: Optional[str] = None,
    robot_id: Optional[str] = None,
    resource_id: Optional[str] = None,
    actor_type: str = "user",
    ip_address: Optional[str] = None,
    metadata: Optional[dict[str, Any]] = None,
) -> AuditLog:
    entry = AuditLog(
        account_id=account_id,
        robot_id=robot_id,
        actor_type=actor_type,
        action=action,
        resource_type=resource_type,
        resource_id=resource_id,
        outcome=outcome,
        ip_address=ip_address,
        metadata_json=metadata or {},
    )
    db.add(entry)
    logger.info(
        "audit action=%s resource=%s:%s outcome=%s account=%s robot=%s",
        action,
        resource_type,
        resource_id or "-",
        outcome,
        account_id or "-",
        robot_id or "-",
    )
    return entry
