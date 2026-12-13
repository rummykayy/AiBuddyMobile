# Local LAN Pilot Runbook (Buddy Cloud + Mock Robot + Android Debug APK)

> **Verification Scope Notice:** This runbook exercises the **Simulated Mock ESP32-S3 Robot** (`mock_buddy_robot.py`) alongside the containerized **Buddy Cloud** stack and **Android Debug APK** on a local LAN before real hardware testing or Google Play Store release.

## 1. Prerequisites
- Docker Desktop / Docker Compose v2
- Python 3.12 (`backend/.venv` or `firmware-integration/mock-robot/.venv`)
- Android phone (or emulator) on the **same Wi-Fi LAN** as your host PC
- Built debug APK: `android/app/build/outputs/apk/debug/app-debug.apk`
- Host LAN IPv4 address (for example `192.168.1.50`, checked via `ipconfig` on Windows)

## 2. Start Buddy Cloud Stack (Docker Compose)
1. Create a local env file from the template (never commit `.env`):
   ```powershell
   Copy-Item infrastructure\docker\.env.example infrastructure\docker\.env
   ```
2. Edit `infrastructure\docker\.env` and populate `BUDDY_JWT_SECRET` (>= 32 chars), `BUDDY_ADMIN_SECRET`, `POSTGRES_PASSWORD`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `GF_SECURITY_ADMIN_PASSWORD`, and optional `GEMINI_API_KEY` + Ed25519 signing keys.
3. Launch FastAPI, PostgreSQL, Redis, MinIO, Prometheus, and Grafana:
   ```powershell
   docker compose -f infrastructure\docker\docker-compose.yml --env-file infrastructure\docker\.env up --build -d
   ```
4. Verify health and metrics:
   - `http://127.0.0.1:8000/health` -> `{"status":"ok",...}`
   - `http://127.0.0.1:8000/ready` -> `{"status":"ready","database":"ok"}`
   - `http://127.0.0.1:8000/metrics` -> Prometheus metrics
   - `http://127.0.0.1:9090` (Prometheus) and `http://127.0.0.1:3000` (Grafana)
   - MinIO console at `http://127.0.0.1:9001` (create bucket `buddy-models` if publishing GGUF artifacts)

## 3. Start Mock ESP32-S3 Robot(s) on the LAN
Start 1 to 5 simulated robots bound to `0.0.0.0` so the Android phone can reach them over LAN Wi-Fi:
```powershell
.\backend\.venv\Scripts\python.exe firmware-integration\mock-robot\mock_buddy_robot.py --host 0.0.0.0 --port 8765 --robot-id buddy-mock-s3-001
```
To test multi-robot isolation (up to 5 paired robots), launch additional instances on ports `8766`–`8769` with distinct `--robot-id` values.

Ensure Windows Firewall allows inbound TCP on ports `8000` (Buddy Cloud) and `8765`–`8769` (Mock Robots) on your private LAN profile.

## 4. Install & Connect the Android Debug APK
1. Sideload the debug APK over ADB:
   ```powershell
   & "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r android\app\build\outputs\apk\debug\app-debug.apk
   ```
   *(If testing via USB with `127.0.0.1` instead of LAN IP, forward ports with `adb reverse tcp:8000 tcp:8000` and `adb reverse tcp:8765 tcp:8765`.)*
2. Debug builds include `network_security_config.xml` allowing cleartext HTTP/`ws://` to local LAN / `localhost` targets (`release` builds enforce TLS).
3. In the Buddy Android app:
   - **Onboarding:** Point Buddy Cloud base URL to `http://<HOST_LAN_IP>:8000`, register/login, and grant explicit Cloud AI consent only if testing Gemini Live.
   - **Models:** Check `/api/v1/models/catalogue` and push/load a Qwen2.5 GGUF model (see `docs/testing/LOCAL_PILOT_RUNBOOK.md` for `adb push` model path & device benchmarking).
   - **Pairing & Conversation:** Connect to `ws://<HOST_LAN_IP>:8765` (debug transport), run voice/text turns, verify `STOP` safety command bypasses the LLM queue, and confirm memories sync via `/api/v1/memory/sync`.

## 5. Stop & Cleanup
```powershell
docker compose -f infrastructure\docker\docker-compose.yml down
```
Stop `mock_buddy_robot.py` processes with `Ctrl+C`.
