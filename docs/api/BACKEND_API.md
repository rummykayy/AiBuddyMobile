# Buddy Cloud Backend API Specification

## Stack
Python 3.12+, FastAPI, PostgreSQL / SQLAlchemy 2.0 ORM, Redis, S3-compatible object storage + CDN, Docker Compose, Prometheus + Grafana.

## Implemented Endpoint Groups
- `/api/v1/auth/*` — Customer registration, login, rotating JWT refresh, current account (`GET /me`), logout, full account deletion (`DELETE /account`).
- `/api/v1/devices/robots/*` & `/api/v1/devices/mobile/register` — Robot pairing (`POST /api/v1/devices/robots/pair`, max 5 active robots per account), robot listing/unpairing, mobile capability registration.
- `/api/v1/memory/sync`, `/api/v1/memory`, `/api/v1/memory/{memory_id}`, `/api/v1/memory/changes` — Account/robot isolated memory sync, conflict resolution, and deletion propagation.
- `/api/v1/models/catalogue`, `/api/v1/models/{model_id}/download-url` — Ed25519-signed canonical manifests (`canonical_manifest`, `public_key_b64`, `download_endpoint`) & authorized presigned download URLs.
- `/api/v1/subscriptions/current`, `/api/v1/subscriptions/plan` — Tier management (`local_free`: 0/0, `memory_plus`: 300s/60 req, `cloud_pro`: 7200s/2000 req).
- `/api/v1/cloud-ai/session-token`, `/api/v1/usage/*` — Explicit-consent short-lived Gemini Live session token issuance and idempotent usage event metering (`/api/v1/usage/events`, `/api/v1/usage/summary`).
- `/health`, `/ready`, `/metrics` — Service health, DB readiness, and Prometheus telemetry.
