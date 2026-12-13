-- Buddy Cloud PostgreSQL Initialization & Migration Schema
-- Aligned with backend/core/models.py

CREATE TABLE IF NOT EXISTS accounts (
    id VARCHAR(36) PRIMARY KEY,
    email VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(512) NOT NULL,
    display_name VARCHAR(120) NOT NULL DEFAULT 'Buddy User',
    role VARCHAR(32) NOT NULL DEFAULT 'user',
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS ix_accounts_email ON accounts (email);

CREATE TABLE IF NOT EXISTS refresh_tokens (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    family_id VARCHAR(36) NOT NULL,
    token_hash VARCHAR(128) NOT NULL UNIQUE,
    device_id VARCHAR(128),
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS ix_refresh_tokens_account_id ON refresh_tokens (account_id);
CREATE INDEX IF NOT EXISTS ix_refresh_tokens_family_id ON refresh_tokens (family_id);

CREATE TABLE IF NOT EXISTS robots (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    robot_uid VARCHAR(128) NOT NULL UNIQUE,
    name VARCHAR(120) NOT NULL,
    firmware_version VARCHAR(64) NOT NULL DEFAULT '1.0.0',
    pairing_key_hash VARCHAR(128) NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    paired_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS ix_robots_account_active ON robots (account_id, is_active);

CREATE TABLE IF NOT EXISTS mobile_devices (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    device_uid VARCHAR(128) NOT NULL,
    platform VARCHAR(32) NOT NULL DEFAULT 'android',
    ram_mb INTEGER NOT NULL DEFAULT 6144,
    app_version VARCHAR(32) NOT NULL DEFAULT '0.1.0',
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_mobile_device_account_uid UNIQUE (account_id, device_uid)
);

CREATE TABLE IF NOT EXISTS memories (
    memory_id VARCHAR(64) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    robot_id VARCHAR(36) REFERENCES robots (id) ON DELETE SET NULL,
    category VARCHAR(32) NOT NULL,
    content TEXT NOT NULL DEFAULT '',
    summary TEXT,
    metadata_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    importance INTEGER NOT NULL DEFAULT 1,
    version INTEGER NOT NULL DEFAULT 1,
    sync_revision BIGINT NOT NULL DEFAULT 1,
    last_mutation_id VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS ix_memories_account_robot ON memories (account_id, robot_id);
CREATE INDEX IF NOT EXISTS ix_memories_account_revision ON memories (account_id, sync_revision);
CREATE INDEX IF NOT EXISTS ix_memories_account_updated ON memories (account_id, updated_at);
CREATE INDEX IF NOT EXISTS ix_memories_last_mutation_id ON memories (last_mutation_id);

CREATE TABLE IF NOT EXISTS memory_mutation_logs (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    memory_id VARCHAR(64) NOT NULL,
    mutation_id VARCHAR(128) NOT NULL,
    resulting_version INTEGER NOT NULL,
    resulting_sync_revision BIGINT NOT NULL,
    applied_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_memory_mutation_account_id UNIQUE (account_id, mutation_id)
);

CREATE TABLE IF NOT EXISTS model_catalogue (
    id VARCHAR(36) PRIMARY KEY,
    model_id VARCHAR(128) NOT NULL UNIQUE,
    name VARCHAR(160) NOT NULL,
    version VARCHAR(64) NOT NULL,
    format VARCHAR(32) NOT NULL DEFAULT 'gguf',
    ram_tier_gb INTEGER NOT NULL,
    min_ram_gb INTEGER NOT NULL,
    max_context_tokens INTEGER NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    object_key VARCHAR(256) NOT NULL,
    signature_alg VARCHAR(32) NOT NULL DEFAULT 'Ed25519',
    signature_b64 TEXT NOT NULL,
    public_key_id VARCHAR(64) NOT NULL,
    license_name VARCHAR(128) NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS subscriptions (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL UNIQUE REFERENCES accounts (id) ON DELETE CASCADE,
    tier VARCHAR(32) NOT NULL DEFAULT 'local_free',
    status VARCHAR(32) NOT NULL DEFAULT 'active',
    monthly_gemini_seconds_limit INTEGER NOT NULL DEFAULT 0,
    monthly_gemini_requests_limit INTEGER NOT NULL DEFAULT 0,
    current_period_start TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    current_period_end TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS usage_events (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    robot_id VARCHAR(36) NOT NULL REFERENCES robots (id) ON DELETE CASCADE,
    provider VARCHAR(32) NOT NULL DEFAULT 'gemini_live',
    session_id VARCHAR(64) NOT NULL,
    duration_seconds INTEGER NOT NULL DEFAULT 0,
    request_count INTEGER NOT NULL DEFAULT 1,
    audio_input_bytes BIGINT NOT NULL DEFAULT 0,
    audio_output_bytes BIGINT NOT NULL DEFAULT 0,
    idempotency_key VARCHAR(128) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_usage_account_idempotency UNIQUE (account_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS ix_usage_account_period ON usage_events (account_id, recorded_at);

CREATE TABLE IF NOT EXISTS cloud_session_tokens (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    robot_id VARCHAR(36) NOT NULL REFERENCES robots (id) ON DELETE CASCADE,
    token_jti VARCHAR(64) NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS audit_logs (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36),
    robot_id VARCHAR(36),
    actor_type VARCHAR(32) NOT NULL DEFAULT 'user',
    action VARCHAR(64) NOT NULL,
    resource_type VARCHAR(64) NOT NULL,
    resource_id VARCHAR(128),
    outcome VARCHAR(16) NOT NULL,
    ip_address VARCHAR(64),
    metadata_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS ix_audit_logs_account_id ON audit_logs (account_id);
CREATE INDEX IF NOT EXISTS ix_audit_logs_action ON audit_logs (action);
