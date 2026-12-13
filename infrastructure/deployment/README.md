# Buddy Cloud Deployment Guide

## Local / Docker Compose Stack

1. Copy `infrastructure/docker/.env.example` to `infrastructure/docker/.env` and fill in generated secrets (`BUDDY_JWT_SECRET`, `POSTGRES_PASSWORD`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `GF_SECURITY_ADMIN_PASSWORD`, and optional `GEMINI_API_KEY` + Ed25519 signing keys).
2. Start the stack from `infrastructure/docker/`:
   ```bash
   docker compose --env-file .env up --build -d
   ```
3. Endpoints:
   - FastAPI docs / health / metrics: `http://localhost:8000/health`, `http://localhost:8000/metrics`
   - MinIO console: `http://localhost:9001` (create bucket `buddy-models` if not already present)
   - Prometheus: `http://localhost:9090`
   - Grafana: `http://localhost:3000`
