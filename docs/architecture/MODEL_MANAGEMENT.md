# Adaptive Model Management

## Candidate RAM Profiles (Benchmark-Gated)
| Device RAM Profile | Candidate Qwen GGUF | Max Context Cap | Notes |
|---|---|---|---|
| 4 GB RAM | 0.5B Q4 | `1024–2048` | Strict memory budget; `lmkd` protection enabled |
| 6 GB RAM | 1B–1.5B Q4 | `2048` | Thermal monitoring active |
| 8 GB RAM | 1.5B–3B Q4 | `2048–4096` | Requires per-device benchmark qualification |
| 12 GB+ RAM | 3B Q4 | `4096` | High-performance tier |

## Memory Pressure & Lifecycle Rules
1. Check `ActivityManager.MemoryInfo.lowMemory` and available memory before loading any model.
2. Subscribe to `ComponentCallbacks2.onTrimMemory()` to reduce context or unload inactive models under OS memory pressure.
3. Never bundle GGUF weights inside the APK.
4. Require explicit customer consent before downloading large weights (with Wi-Fi-only toggle).
5. Verify manifest digital signature + SHA-256 + GGUF header metadata before activation.
6. Keep previous working model until new model passes smoke benchmark; support instant rollback.
7. Check commercial licensing before publishing any model in `models/manifests/`.
