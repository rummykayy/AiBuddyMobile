"""Identity API routes (/api/v1/auth/*)."""

from __future__ import annotations

from fastapi import APIRouter, Depends, Request, Response, status
from sqlalchemy.ext.asyncio import AsyncSession

from core.database import get_db
from core.models import Account
from identity.dependencies import get_current_account
from identity.schemas import (
    AccountOut,
    LoginRequest,
    LogoutRequest,
    RefreshRequest,
    RegisterRequest,
    TokenPairResponse,
)
from identity.service import (
    delete_account_and_data,
    login_account,
    register_account,
    revoke_refresh_token,
    rotate_refresh_token,
)

router = APIRouter(prefix="/api/v1/auth", tags=["identity"])


def _to_account_out(account: Account) -> AccountOut:
    return AccountOut(
        account_id=account.id,
        email=account.email,
        display_name=account.display_name,
        role=account.role,
        is_active=account.is_active,
        created_at=account.created_at,
    )


@router.post("/register", response_model=TokenPairResponse, status_code=status.HTTP_201_CREATED)
async def register(
    payload: RegisterRequest,
    request: Request,
    db: AsyncSession = Depends(get_db),
) -> TokenPairResponse:
    ip = request.client.host if request.client else None
    account, access, refresh, expires_in = await register_account(
        db,
        email=payload.email,
        password=payload.password,
        display_name=payload.display_name,
        device_id=payload.device_id,
        ip_address=ip,
    )
    return TokenPairResponse(
        access_token=access,
        refresh_token=refresh,
        expires_in=expires_in,
        account=_to_account_out(account),
    )


@router.post("/login", response_model=TokenPairResponse)
async def login(
    payload: LoginRequest,
    request: Request,
    db: AsyncSession = Depends(get_db),
) -> TokenPairResponse:
    ip = request.client.host if request.client else None
    account, access, refresh, expires_in = await login_account(
        db,
        email=payload.email,
        password=payload.password,
        device_id=payload.device_id,
        ip_address=ip,
    )
    return TokenPairResponse(
        access_token=access,
        refresh_token=refresh,
        expires_in=expires_in,
        account=_to_account_out(account),
    )


@router.post("/refresh", response_model=TokenPairResponse)
async def refresh(
    payload: RefreshRequest,
    request: Request,
    db: AsyncSession = Depends(get_db),
) -> TokenPairResponse:
    ip = request.client.host if request.client else None
    account, access, new_refresh, expires_in = await rotate_refresh_token(
        db,
        raw_refresh_token=payload.refresh_token,
        ip_address=ip,
    )
    return TokenPairResponse(
        access_token=access,
        refresh_token=new_refresh,
        expires_in=expires_in,
        account=_to_account_out(account),
    )


@router.post("/logout", status_code=status.HTTP_204_NO_CONTENT)
async def logout(
    payload: LogoutRequest,
    db: AsyncSession = Depends(get_db),
) -> Response:
    await revoke_refresh_token(db, payload.refresh_token)
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.get("/me", response_model=AccountOut)
async def me(current_account: Account = Depends(get_current_account)) -> AccountOut:
    return _to_account_out(current_account)


@router.delete("/account", status_code=status.HTTP_204_NO_CONTENT)
async def delete_my_account(
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> Response:
    ip = request.client.host if request.client else None
    await delete_account_and_data(db, current_account, ip_address=ip)
    return Response(status_code=status.HTTP_204_NO_CONTENT)
