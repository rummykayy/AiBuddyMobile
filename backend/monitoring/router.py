"""Health, readiness, and Prometheus /metrics endpoints."""

from __future__ import annotations

from pathlib import Path

from fastapi import APIRouter, HTTPException, Response
from fastapi.responses import HTMLResponse, JSONResponse
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest

from core.config import get_settings
from core.database import check_db_health

router = APIRouter(tags=["monitoring"])
_TEST_BENCH_PATH = Path(__file__).with_name("test_bench.html")


@router.get("/health")
async def health() -> dict[str, str]:
    settings = get_settings()
    return {
        "status": "ok",
        "service": settings.app_name,
        "version": settings.app_version,
    }


@router.get("/ready")
async def ready() -> Response:
    db_ok = await check_db_health()
    if not db_ok:
        return JSONResponse(status_code=503, content={"status": "degraded", "database": "unreachable"})
    return JSONResponse(status_code=200, content={"status": "ready", "database": "ok"})


@router.get("/metrics")
async def metrics() -> Response:
    return Response(content=generate_latest(), media_type=CONTENT_TYPE_LATEST)


@router.get("/test", response_class=HTMLResponse)
async def laptop_test_bench() -> HTMLResponse:
    settings = get_settings()
    if settings.buddy_env.lower() == "production":
        raise HTTPException(status_code=404, detail="Test bench disabled in production")
    return HTMLResponse(content=_TEST_BENCH_PATH.read_text(encoding="utf-8"))
