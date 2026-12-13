"""Signed model catalogue service with Ed25519 manifests and presigned URLs."""

from __future__ import annotations

import base64
import hashlib
import hmac
from datetime import datetime, timedelta, timezone
from typing import Optional

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat, PublicFormat
from fastapi import HTTPException, status
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from core.audit import record_audit_event
from core.config import get_settings
from core.models import ModelCatalogueEntry
from core.module_loader import load_hyphen_submodule
from core.security import (
    canonical_model_manifest_bytes,
    sign_manifest_ed25519,
    verify_manifest_ed25519,
)

schemas = load_hyphen_submodule("model-catalogue", "schemas")

# Ephemeral dev/test Ed25519 keypair generated at runtime only when env keys are unset
_ephemeral_priv_b64: Optional[str] = None
_ephemeral_pub_b64: Optional[str] = None


def get_signing_keys() -> tuple[Optional[str], str, str]:
    """Returns (private_key_b64_or_None, public_key_b64, key_id)."""
    global _ephemeral_priv_b64, _ephemeral_pub_b64
    settings = get_settings()
    if settings.model_signing_public_key_b64:
        return (
            settings.model_signing_private_key_b64,
            settings.model_signing_public_key_b64,
            settings.model_signing_key_id,
        )
    if settings.model_signing_private_key_b64:
        raw = base64.b64decode(settings.model_signing_private_key_b64)
        priv = Ed25519PrivateKey.from_private_bytes(raw)
        pub_b64 = base64.b64encode(priv.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)).decode("ascii")
        return settings.model_signing_private_key_b64, pub_b64, settings.model_signing_key_id

    if settings.buddy_env.lower() == "production":
        raise RuntimeError("BUDDY_MODEL_SIGNING_PUBLIC_KEY must be configured in production")

    if _ephemeral_priv_b64 is None or _ephemeral_pub_b64 is None:
        priv = Ed25519PrivateKey.generate()
        _ephemeral_priv_b64 = base64.b64encode(
            priv.private_bytes(Encoding.Raw, PrivateFormat.Raw, NoEncryption())
        ).decode("ascii")
        _ephemeral_pub_b64 = base64.b64encode(
            priv.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
        ).decode("ascii")
    return _ephemeral_priv_b64, _ephemeral_pub_b64, settings.model_signing_key_id


def _canonical_for_entry(entry: ModelCatalogueEntry) -> bytes:
    return canonical_model_manifest_bytes(
        model_id=entry.model_id,
        version=entry.version,
        format=entry.format,
        sha256=entry.sha256,
        size_bytes=entry.size_bytes,
        ram_tier_gb=entry.ram_tier_gb,
        max_context_tokens=entry.max_context_tokens,
    )


def _to_out(entry: ModelCatalogueEntry, pub_b64: str):
    canonical_str = _canonical_for_entry(entry).decode("utf-8")
    return schemas.ModelCatalogueItemOut(
        model_id=entry.model_id,
        name=entry.name,
        version=entry.version,
        format=entry.format,
        ram_tier_gb=entry.ram_tier_gb,
        min_ram_gb=entry.min_ram_gb,
        max_context_tokens=entry.max_context_tokens,
        size_bytes=entry.size_bytes,
        sha256=entry.sha256,
        signature_alg=entry.signature_alg,
        signature_b64=entry.signature_b64,
        public_key_id=entry.public_key_id,
        public_key_b64=pub_b64,
        canonical_manifest=canonical_str,
        license_name=entry.license_name,
        is_active=entry.is_active,
        download_endpoint=f"/api/v1/models/{entry.model_id}/download-url",
    )


async def seed_default_catalogue(db: AsyncSession) -> None:
    res = await db.execute(select(ModelCatalogueEntry.id).limit(1))
    if res.scalar_one_or_none() is not None:
        return

    priv_b64, _, key_id = get_signing_keys()
    if not priv_b64:
        return

    defaults = [
        {
            "model_id": "qwen2.5-0.5b-instruct-q4_k_m",
            "name": "Qwen 2.5 0.5B Instruct (Q4_K_M)",
            "version": "1.0.0",
            "format": "gguf",
            "ram_tier_gb": 4,
            "min_ram_gb": 4,
            "max_context_tokens": 1024,
            "size_bytes": 412_000_000,
            "sha256": "a" * 64,
            "object_key": "qwen/qwen2.5-0.5b-instruct-q4_k_m.gguf",
            "license_name": "Apache-2.0",
        },
        {
            "model_id": "qwen2.5-1.5b-instruct-q4_k_m",
            "name": "Qwen 2.5 1.5B Instruct (Q4_K_M)",
            "version": "1.0.0",
            "format": "gguf",
            "ram_tier_gb": 6,
            "min_ram_gb": 6,
            "max_context_tokens": 2048,
            "size_bytes": 986_000_000,
            "sha256": "b" * 64,
            "object_key": "qwen/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            "license_name": "Apache-2.0",
        },
        {
            "model_id": "qwen2.5-3b-instruct-q4_k_m",
            "name": "Qwen 2.5 3B Instruct (Q4_K_M)",
            "version": "1.0.0",
            "format": "gguf",
            "ram_tier_gb": 8,
            "min_ram_gb": 8,
            "max_context_tokens": 4096,
            "size_bytes": 1_930_000_000,
            "sha256": "c" * 64,
            "object_key": "qwen/qwen2.5-3b-instruct-q4_k_m.gguf",
            "license_name": "Qwen-Research-Check-Before-Commercial",
        },
    ]

    for item in defaults:
        manifest_bytes = canonical_model_manifest_bytes(
            model_id=item["model_id"],
            version=item["version"],
            format=item["format"],
            sha256=item["sha256"],
            size_bytes=item["size_bytes"],
            ram_tier_gb=item["ram_tier_gb"],
            max_context_tokens=item["max_context_tokens"],
        )
        sig_b64 = sign_manifest_ed25519(manifest_bytes, priv_b64)
        db.add(
            ModelCatalogueEntry(
                **item,
                signature_alg="Ed25519",
                signature_b64=sig_b64,
                public_key_id=key_id,
                is_active=True,
            )
        )
    await db.commit()


async def list_catalogue(
    db: AsyncSession,
    *,
    ram_gb: Optional[int] = None,
    format_filter: Optional[str] = None,
    active_only: bool = True,
):
    _, pub_b64, key_id = get_signing_keys()
    stmt = select(ModelCatalogueEntry)
    if active_only:
        stmt = stmt.where(ModelCatalogueEntry.is_active.is_(True))
    if ram_gb is not None:
        stmt = stmt.where(ModelCatalogueEntry.min_ram_gb <= ram_gb)
    if format_filter is not None:
        stmt = stmt.where(ModelCatalogueEntry.format == format_filter)
    stmt = stmt.order_by(ModelCatalogueEntry.ram_tier_gb.asc())

    res = await db.execute(stmt)
    entries = list(res.scalars().all())
    return schemas.ModelCatalogueResponse(
        models=[_to_out(e, pub_b64) for e in entries],
        public_key_id=key_id,
        public_key_b64=pub_b64,
    )


async def publish_model_entry(db: AsyncSession, payload):
    priv_b64, pub_b64, key_id = get_signing_keys()
    manifest_bytes = canonical_model_manifest_bytes(
        model_id=payload.model_id,
        version=payload.version,
        format=payload.format,
        sha256=payload.sha256,
        size_bytes=payload.size_bytes,
        ram_tier_gb=payload.ram_tier_gb,
        max_context_tokens=payload.max_context_tokens,
    )
    if payload.signature_b64:
        if not verify_manifest_ed25519(manifest_bytes, payload.signature_b64, pub_b64):
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="Provided Ed25519 signature failed verification",
            )
        sig_b64 = payload.signature_b64
    else:
        if not priv_b64:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="signature_b64 is required when server signing key is not configured",
            )
        sig_b64 = sign_manifest_ed25519(manifest_bytes, priv_b64)

    res = await db.execute(
        select(ModelCatalogueEntry).where(ModelCatalogueEntry.model_id == payload.model_id)
    )
    entry = res.scalar_one_or_none()
    if entry is None:
        entry = ModelCatalogueEntry(
            model_id=payload.model_id,
            name=payload.name,
            version=payload.version,
            format=payload.format,
            ram_tier_gb=payload.ram_tier_gb,
            min_ram_gb=payload.min_ram_gb,
            max_context_tokens=payload.max_context_tokens,
            size_bytes=payload.size_bytes,
            sha256=payload.sha256.lower(),
            object_key=payload.object_key,
            signature_alg="Ed25519",
            signature_b64=sig_b64,
            public_key_id=key_id,
            license_name=payload.license_name,
            is_active=payload.is_active,
        )
        db.add(entry)
    else:
        entry.name = payload.name
        entry.version = payload.version
        entry.format = payload.format
        entry.ram_tier_gb = payload.ram_tier_gb
        entry.min_ram_gb = payload.min_ram_gb
        entry.max_context_tokens = payload.max_context_tokens
        entry.size_bytes = payload.size_bytes
        entry.sha256 = payload.sha256.lower()
        entry.object_key = payload.object_key
        entry.signature_b64 = sig_b64
        entry.public_key_id = key_id
        entry.license_name = payload.license_name
        entry.is_active = payload.is_active

    await record_audit_event(
        db,
        actor_type="admin",
        action="model.published",
        resource_type="model",
        resource_id=payload.model_id,
        outcome="allow",
        metadata={"version": payload.version, "sha256": payload.sha256.lower()},
    )
    await db.commit()
    await db.refresh(entry)
    return _to_out(entry, pub_b64)


def _generate_presigned_download_url(entry: ModelCatalogueEntry, expires_at: datetime) -> str:
    settings = get_settings()
    if settings.s3_endpoint_url and settings.s3_access_key and settings.s3_secret_key:
        import boto3
        from botocore.config import Config

        endpoint = settings.s3_public_endpoint_url or settings.s3_endpoint_url
        s3 = boto3.client(
            "s3",
            endpoint_url=endpoint,
            aws_access_key_id=settings.s3_access_key,
            aws_secret_access_key=settings.s3_secret_key,
            region_name=settings.s3_region,
            config=Config(signature_version="s3v4"),
        )
        return s3.generate_presigned_url(
            ClientMethod="get_object",
            Params={"Bucket": settings.s3_bucket, "Key": entry.object_key},
            ExpiresIn=settings.download_url_ttl_seconds,
        )

    # Signed dev/test fallback URL when MinIO/S3 env vars are not configured
    exp_ts = int(expires_at.timestamp())
    signing_secret = (settings.jwt_secret_key or "").encode("utf-8")
    msg = f"{entry.model_id}:{entry.object_key}:{exp_ts}".encode("utf-8")
    sig = hmac.new(signing_secret, msg, hashlib.sha256).hexdigest()
    return f"https://models.buddy.local/{entry.object_key}?expires={exp_ts}&sig={sig}"


async def create_download_url(
    db: AsyncSession,
    *,
    account_id: str,
    model_id: str,
    ip_address: Optional[str] = None,
):
    settings = get_settings()
    _, pub_b64, _ = get_signing_keys()
    res = await db.execute(
        select(ModelCatalogueEntry).where(
            ModelCatalogueEntry.model_id == model_id,
            ModelCatalogueEntry.is_active.is_(True),
        )
    )
    entry = res.scalar_one_or_none()
    if entry is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Model not found")

    expires_at = datetime.now(timezone.utc) + timedelta(seconds=settings.download_url_ttl_seconds)
    url = _generate_presigned_download_url(entry, expires_at)

    await record_audit_event(
        db,
        account_id=account_id,
        action="model.download_url_issued",
        resource_type="model",
        resource_id=model_id,
        outcome="allow",
        ip_address=ip_address,
    )
    await db.commit()

    return schemas.ModelDownloadUrlResponse(
        model_id=entry.model_id,
        version=entry.version,
        download_url=url,
        expires_at=expires_at,
        sha256=entry.sha256,
        size_bytes=entry.size_bytes,
        signature_alg=entry.signature_alg,
        signature_b64=entry.signature_b64,
        public_key_id=entry.public_key_id,
        public_key_b64=pub_b64,
        canonical_manifest=_canonical_for_entry(entry).decode("utf-8"),
    )
