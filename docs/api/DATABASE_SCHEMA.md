# Database Schema (Room & PostgreSQL)

## Android Room (Local-First)
- `accounts` (active signed-in profile metadata)
- `robots` (`robot_id`, `account_id`, `name`, `firmware_version`, `last_seen`, `ai_mode`, `config_json`)
- `conversations` & `messages` (strictly keyed by `account_id` + `robot_id` + `session_id`)
- `memories` (`memory_id`, `account_id`, `robot_id`, `category`, `content`, `version`, `is_deleted`)
- `memory_sync_queue` (idempotent `event_id`, retry count, last error)
- `installed_models` & `device_benchmarks`

## PostgreSQL (Buddy Cloud)
- Mirrors account, robot registry, versioned memory records, audit logs, model manifests, OTA metadata, and metered cloud AI usage ledgers.
