"""Environment-driven configuration for Buddy Cloud backend.

All secrets (JWT signing keys, Gemini API keys, admin secrets, object storage
credentials, database URLs) are loaded from environment variables and never
hardcoded in source code.
"""

from __future__ import annotations

import os
import secrets
from functools import lru_cache
from typing import Optional

from pydantic import Field, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    app_name: str = "Buddy Cloud API"
    app_version: str = "0.1.0"
    buddy_env: str = Field(default="development", alias="BUDDY_ENV")

    # Database & Cache (read from env; local dev/test falls back to SQLite when unset)
    database_url: Optional[str] = Field(default=None, alias="DATABASE_URL")
    redis_url: Optional[str] = Field(default=None, alias="REDIS_URL")

    # JWT & Auth secrets (never hardcoded; ephemeral in non-production if unset)
    jwt_secret_key: Optional[str] = Field(default=None, alias="BUDDY_JWT_SECRET")
    jwt_algorithm: str = "HS256"
    jwt_issuer: str = "buddy-cloud"
    access_token_ttl_seconds: int = Field(default=900, alias="BUDDY_ACCESS_TOKEN_TTL_SECONDS")
    refresh_token_ttl_seconds: int = Field(default=2592000, alias="BUDDY_REFRESH_TOKEN_TTL_SECONDS")

    # Admin & External provider credentials (must come from env vars)
    admin_secret: Optional[str] = Field(default=None, alias="BUDDY_ADMIN_SECRET")
    gemini_api_key: Optional[str] = Field(default=None, alias="GEMINI_API_KEY")
    cloud_ai_relay_url: str = Field(
        default="wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent",
        alias="BUDDY_CLOUD_AI_RELAY_URL",
    )
    cloud_ai_session_ttl_seconds: int = Field(default=300, alias="BUDDY_CLOUD_AI_SESSION_TTL_SECONDS")

    # Ed25519 signing keys for model catalogue metadata (base64 raw 32-byte keys or PEM)
    model_signing_private_key_b64: Optional[str] = Field(default=None, alias="BUDDY_MODEL_SIGNING_PRIVATE_KEY")
    model_signing_public_key_b64: Optional[str] = Field(default=None, alias="BUDDY_MODEL_SIGNING_PUBLIC_KEY")
    model_signing_key_id: str = Field(default="buddy-model-key-v1", alias="BUDDY_MODEL_SIGNING_KEY_ID")

    # Object storage (MinIO / S3) for model downloads
    s3_endpoint_url: Optional[str] = Field(default=None, alias="S3_ENDPOINT_URL")
    s3_public_endpoint_url: Optional[str] = Field(default=None, alias="S3_PUBLIC_ENDPOINT_URL")
    s3_bucket: str = Field(default="buddy-models", alias="S3_BUCKET")
    s3_access_key: Optional[str] = Field(default=None, alias="S3_ACCESS_KEY")
    s3_secret_key: Optional[str] = Field(default=None, alias="S3_SECRET_KEY")
    s3_region: str = Field(default="us-east-1", alias="S3_REGION")
    download_url_ttl_seconds: int = Field(default=600, alias="BUDDY_DOWNLOAD_URL_TTL_SECONDS")

    # Product & security limits
    max_paired_robots_per_account: int = 5
    rate_limit_requests_per_minute: int = Field(default=120, alias="BUDDY_RATE_LIMIT_RPM")
    auth_rate_limit_requests_per_minute: int = Field(default=30, alias="BUDDY_AUTH_RATE_LIMIT_RPM")

    @model_validator(mode="after")
    def _validate_runtime_secrets(self) -> "Settings":
        env = self.buddy_env.lower()
        if env == "production":
            if not self.jwt_secret_key or len(self.jwt_secret_key) < 32:
                raise RuntimeError("BUDDY_JWT_SECRET (>= 32 chars) must be set in production")
            if not self.database_url:
                raise RuntimeError("DATABASE_URL must be set in production")
        else:
            if not self.jwt_secret_key:
                # Generate an ephemeral per-process secret for dev/test if env var is unset
                self.jwt_secret_key = secrets.token_urlsafe(48)
            if not self.database_url:
                self.database_url = os.getenv("BUDDY_DEV_DATABASE_URL", "sqlite+aiosqlite:///./buddy_cloud_dev.db")
        return self


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    return Settings()


def reset_settings_cache() -> None:
    get_settings.cache_clear()
