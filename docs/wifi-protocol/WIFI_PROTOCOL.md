# Buddy Wi-Fi WebSocket Protocol Specification (v1)

## Transport Profiles
- **Production Profile (`wss://`):** TLS-encrypted WebSocket with pinned robot device certificate or PSK.
- **Local Dev / Memory-Constrained Profile (`ws://`):** Available ONLY when explicitly enabled in debug/mock profiles or if ESP32-S3 Mini free SRAM cannot sustain simultaneous mbedTLS + BLE + audio buffers (in which case application-layer HMAC/encryption envelopes are required).
- **Audio Frames:** Binary WebSocket frames (never JSON/base64) with a compact 16-byte binary header (`magic`, `version`, `flags`, `sequence`, `timestamp_ms`, `payload_len`) followed by raw PCM/Opus bytes.
- **Discovery:** mDNS (`_buddy-robot._tcp.local.`) for local IP resolution only; NEVER used for authentication.
- **BLE Handoff:** Once Wi-Fi WebSocket `session.start` succeeds, BLE may optionally remain connected for low-power fallback or disconnect to reclaim ESP32-S3 SRAM/radio airtime (configurable per firmware capability).

## Envelope Schema
```json
{
  "protocol_version": 1,
  "robot_id": "buddy-unique-id",
  "session_id": "session-id",
  "message_id": "unique-id",
  "sequence": 104,
  "type": "robot.status",
  "timestamp": 1797100000,
  "payload": {}
}
```

## Required Message Types
`session.start`, `session.end`, `audio.start`, `audio.chunk`, `audio.end`, `transcript.partial`, `ai.token`, `ai.response`, `robot.command`, `robot.ack`, `robot.status`, `robot.error`, `connection.heartbeat`.
