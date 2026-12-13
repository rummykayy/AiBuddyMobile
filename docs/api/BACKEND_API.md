# Buddy Cloud Backend API Specification (Phase 6 / 8)

## Stack
Python 3.12+, FastAPI, PostgreSQL, Redis, S3-compatible object storage + CDN, Docker Compose, Prometheus + Grafana.

## Planned Endpoint Groups
- `/api/v1/auth/*` — Customer registration, login, short-lived JWT refresh, account deletion.
- `/api/v1/robots/*` — Robot registration, per-device credential issuance, unpairing.
- `/api/v1/memory/sync`, `/api/v1/memory`, `/api/v1/memory/{memory_id}`, `/api/v1/memory/changes` — Account/robot isolated memory sync & deletion.
- `/api/v1/models/catalogue`, `/api/v1/models/{model_id}/download-url` — Signed manifests & authorized model URLs.
- `/api/v1/cloud-ai/session-token`, `/api/v1/usage/*` — Short-lived Gemini credential mediation & quota metering.
- `/health`, `/metrics` — Service health and Prometheus telemetry.
