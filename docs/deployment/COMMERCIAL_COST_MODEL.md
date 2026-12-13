# Commercial Product Tiers & Cost Model

## Product Capabilities
1. **Buddy Local (Base):** On-device Qwen GGUF inference, robot control, basic voice/text conversation, ESP32-S3 offline fallback. Zero per-token cloud inference cost.
2. **Buddy Memory:** Encrypted multi-device memory sync, long-term summaries, preference backup.
3. **Buddy Cloud AI:** Metered Gemini Live sessions backed by monthly usage allowances and per-(customer, robot) usage tracking (session duration, request count, audio I/O where available).

## Cost Controls
- Default routing resolves simple/control/ordinary queries on-phone via Local Qwen.
- Cloud Gemini Live requires explicit customer authorization, active quota, and backend-mediated short-lived credentials.
- No GPU inference server is deployed for Qwen unless mobile benchmarks demonstrate a gap.
