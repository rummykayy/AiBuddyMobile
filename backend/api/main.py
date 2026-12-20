"""Buddy Cloud FastAPI application factory."""

from __future__ import annotations

from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware

from core.config import get_settings
from core.database import dispose_db, get_session_factory, init_db
from core.module_loader import ensure_hyphen_modules_loaded, load_hyphen_submodule
from core.rate_limit import RateLimitMiddleware
from identity.router import router as identity_router
from monitoring.metrics import PrometheusMetricsMiddleware
from monitoring.router import router as monitoring_router
from subscription.router import router as subscription_router

ensure_hyphen_modules_loaded()
device_router = load_hyphen_submodule("device-registry", "router").router
memory_router = load_hyphen_submodule("memory-service", "router").router
model_catalogue_router = load_hyphen_submodule("model-catalogue", "router").router
model_catalogue_service = load_hyphen_submodule("model-catalogue", "service")
usage_router = load_hyphen_submodule("usage-metering", "router").router


@asynccontextmanager
async def lifespan(_app: FastAPI):
    await init_db()
    factory = get_session_factory()
    async with factory() as session:
        await model_catalogue_service.seed_default_catalogue(session)
    try:
        yield
    finally:
        await dispose_db()


def create_app() -> FastAPI:
    settings = get_settings()
    is_prod = settings.buddy_env.lower() == "production"
    application = FastAPI(
        title=settings.app_name,
        version=settings.app_version,
        lifespan=lifespan,
        docs_url=None if is_prod else "/docs",
        redoc_url=None if is_prod else "/redoc",
        openapi_url=None if is_prod else "/openapi.json",
    )

    application.add_middleware(
        CORSMiddleware,
        allow_origins=[],
        allow_credentials=False,
        allow_methods=["GET", "POST", "PUT", "DELETE", "OPTIONS"],
        allow_headers=["Authorization", "Content-Type", "X-Admin-Secret"],
    )
    application.add_middleware(RateLimitMiddleware)
    application.add_middleware(PrometheusMetricsMiddleware)

    application.include_router(monitoring_router)
    application.include_router(identity_router)
    application.include_router(device_router)
    application.include_router(memory_router)
    application.include_router(model_catalogue_router)
    application.include_router(subscription_router)
    application.include_router(usage_router)

    return application


app = create_app()
