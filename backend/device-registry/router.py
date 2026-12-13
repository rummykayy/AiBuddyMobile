"""Device registry API routes (/api/v1/devices/*)."""

from __future__ import annotations

from fastapi import APIRouter, Depends, Request, Response, status
from sqlalchemy.ext.asyncio import AsyncSession

from core.database import get_db
from core.models import Account, RobotDevice
from core.module_loader import load_hyphen_submodule
from identity.dependencies import get_current_account

schemas = load_hyphen_submodule("device-registry", "schemas")
service = load_hyphen_submodule("device-registry", "service")

router = APIRouter(prefix="/api/v1/devices", tags=["device-registry"])


def _to_robot_out(robot: RobotDevice):
    return schemas.RobotOut(
        robot_id=robot.id,
        account_id=robot.account_id,
        robot_uid=robot.robot_uid,
        name=robot.name,
        firmware_version=robot.firmware_version,
        is_active=robot.is_active,
        paired_at=robot.paired_at,
        last_seen_at=robot.last_seen_at,
    )


@router.post("/robots/pair", response_model=schemas.RobotOut, status_code=status.HTTP_201_CREATED)
async def pair_robot_endpoint(
    payload: schemas.PairRobotRequest,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    ip = request.client.host if request.client else None
    robot = await service.pair_robot(
        db,
        account_id=current_account.id,
        robot_uid=payload.robot_uid,
        name=payload.name,
        firmware_version=payload.firmware_version,
        pairing_proof=payload.pairing_proof,
        ip_address=ip,
    )
    return _to_robot_out(robot)


@router.get("/robots", response_model=list[schemas.RobotOut])
async def list_robots_endpoint(
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    robots = await service.list_robots(db, account_id=current_account.id)
    return [_to_robot_out(r) for r in robots]


@router.get("/robots/{robot_id}", response_model=schemas.RobotOut)
async def get_robot_endpoint(
    robot_id: str,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    ip = request.client.host if request.client else None
    robot = await service.require_owned_robot(db, account_id=current_account.id, robot_id=robot_id, ip_address=ip)
    return _to_robot_out(robot)


@router.delete("/robots/{robot_id}", status_code=status.HTTP_204_NO_CONTENT)
async def unpair_robot_endpoint(
    robot_id: str,
    request: Request,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
) -> Response:
    ip = request.client.host if request.client else None
    await service.unpair_robot(db, account_id=current_account.id, robot_id=robot_id, ip_address=ip)
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.post("/mobile/register", response_model=schemas.MobileDeviceOut)
async def register_mobile_endpoint(
    payload: schemas.RegisterMobileDeviceRequest,
    current_account: Account = Depends(get_current_account),
    db: AsyncSession = Depends(get_db),
):
    device = await service.register_mobile_device(
        db,
        account_id=current_account.id,
        device_uid=payload.device_uid,
        platform=payload.platform,
        ram_mb=payload.ram_mb,
        app_version=payload.app_version,
    )
    return schemas.MobileDeviceOut(
        device_id=device.id,
        account_id=device.account_id,
        device_uid=device.device_uid,
        platform=device.platform,
        ram_mb=device.ram_mb,
        app_version=device.app_version,
        last_seen_at=device.last_seen_at,
    )
