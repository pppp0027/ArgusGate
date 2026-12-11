-- Task 011: configuration center persistence. All content is canonical JSON; hashes are computed
-- by the application. Timestamps are stored with time zone.

CREATE TABLE version_sequence (
    id INT PRIMARY KEY,
    next_version_number BIGINT NOT NULL,
    CONSTRAINT version_sequence_singleton CHECK (id = 1)
);

CREATE TABLE config_version (
    id VARCHAR(36) PRIMARY KEY,
    version_number BIGINT NOT NULL UNIQUE,
    content TEXT NOT NULL,
    content_sha256 VARCHAR(64) NOT NULL,
    content_md5 VARCHAR(32) NOT NULL,
    route_count INT NOT NULL,
    api_key_count INT NOT NULL,
    source_version_id VARCHAR(36),
    change_reason VARCHAR(200) NOT NULL,
    created_by VARCHAR(64) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX config_version_sha256_idx ON config_version (content_sha256);
CREATE INDEX config_version_source_idx ON config_version (source_version_id);

CREATE TABLE publication_state (
    id INT PRIMARY KEY,
    desired_version_id VARCHAR(36),
    desired_outbox_id VARCHAR(36),
    confirmed_version_id VARCHAR(36),
    confirmed_nacos_md5 VARCHAR(32),
    active_outbox_id VARCHAR(36),
    state_revision BIGINT NOT NULL,
    updated_by VARCHAR(64) NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT publication_state_singleton CHECK (id = 1)
);

CREATE TABLE publish_outbox (
    id VARCHAR(36) PRIMARY KEY,
    version_id VARCHAR(36) NOT NULL,
    state_revision BIGINT NOT NULL UNIQUE,
    previous_confirmed_version_id VARCHAR(36),
    cas_base_md5 VARCHAR(32),
    write_intent_at TIMESTAMP WITH TIME ZONE,
    recovery_required BOOLEAN NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempt_count INT NOT NULL,
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    lease_owner VARCHAR(64),
    lease_until TIMESTAMP WITH TIME ZONE,
    lease_token VARCHAR(36),
    last_error_code VARCHAR(64),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX publish_outbox_status_idx ON publish_outbox (status, next_attempt_at);
CREATE INDEX publish_outbox_version_idx ON publish_outbox (version_id, created_at);

CREATE TABLE audit_event (
    id VARCHAR(36) PRIMARY KEY,
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    actor VARCHAR(64) NOT NULL,
    action VARCHAR(32) NOT NULL,
    version_id VARCHAR(36),
    source_version_id VARCHAR(36),
    result VARCHAR(16) NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    detail_code VARCHAR(128)
);

CREATE INDEX audit_event_occurred_idx ON audit_event (occurred_at);
CREATE INDEX audit_event_version_idx ON audit_event (version_id);

CREATE TABLE idempotency_record (
    actor VARCHAR(64) NOT NULL,
    operation VARCHAR(32) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_status INT NOT NULL,
    response_body TEXT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (actor, operation, idempotency_key)
);

INSERT INTO version_sequence (id, next_version_number) VALUES (1, 1);
INSERT INTO publication_state (id, desired_version_id, desired_outbox_id, confirmed_version_id,
                               confirmed_nacos_md5, active_outbox_id, state_revision, updated_by, updated_at)
VALUES (1, NULL, NULL, NULL, NULL, NULL, 0, 'system', CURRENT_TIMESTAMP);
