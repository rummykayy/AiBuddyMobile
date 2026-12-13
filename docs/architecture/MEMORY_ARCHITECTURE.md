# Memory Architecture (Local-First)

## Categories
- `SESSION`: Ephemeral active turn context.
- `SHORT_TERM`: Recent per-robot conversation turns.
- `LONG_TERM`: Explicitly approved facts and summaries.
- `USER_PREFERENCE`: Language, voice, personality settings.
- `ROBOT_CONFIG`: Per-robot name, audio routing, operational thresholds.

## Isolation & Sync Invariants
- Every record carries `(memory_id, account_id, robot_id?, version, updated_at, deleted_at)`.
- Room database serves as local source of truth on Android, backed by an idempotent `pending_sync_queue` processed by WorkManager.
- Deletion propagates from Android -> Buddy Cloud -> authorized peer devices.
- Raw audio recordings are never uploaded as memory items by default.
