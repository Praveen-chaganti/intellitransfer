ALTER TABLE participant ADD COLUMN owner_subject TEXT;
ALTER TABLE participant ADD COLUMN intake_subject TEXT;
ALTER TABLE participant ADD COLUMN contact_email TEXT;
ALTER TABLE file_registration_version ADD COLUMN candidate_schema JSONB;

CREATE TABLE endpoint (
    id UUID PRIMARY KEY,
    participant_id UUID NOT NULL REFERENCES participant(id),
    name TEXT NOT NULL,
    protocol TEXT NOT NULL CHECK (protocol IN ('LOCAL','HTTPS','S3','SFTP')),
    address TEXT NOT NULL,
    test_address TEXT NOT NULL,
    credential_ref TEXT,
    host_fingerprint TEXT,
    UNIQUE(participant_id, name),
    CHECK (address <> test_address)
);

CREATE TABLE pgp_key (
    id UUID PRIMARY KEY,
    participant_id UUID NOT NULL REFERENCES participant(id),
    name TEXT NOT NULL,
    purpose TEXT NOT NULL CHECK (purpose IN ('INBOUND','OUTBOUND','SIGN','VERIFY')),
    certificate TEXT NOT NULL,
    fingerprint TEXT NOT NULL,
    private_ref TEXT,
    expires_at TIMESTAMPTZ,
    state TEXT NOT NULL DEFAULT 'CANDIDATE' CHECK (state IN ('CANDIDATE','ACTIVE','RETIRING','REVOKED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(participant_id, purpose, fingerprint)
);

CREATE TABLE transfer_contract (
    registration_id UUID NOT NULL,
    version INTEGER NOT NULL,
    schema JSONB NOT NULL,
    business_purpose TEXT NOT NULL,
    retention_days INTEGER NOT NULL CHECK (retention_days BETWEEN 1 AND 3650),
    source_endpoint UUID REFERENCES endpoint(id),
    source_name TEXT,
    interval_minutes INTEGER CHECK (interval_minutes >= 5),
    next_run TIMESTAMPTZ,
    inbound_key UUID REFERENCES pgp_key(id),
    sender_key UUID REFERENCES pgp_key(id),
    deny_sensitive BOOLEAN NOT NULL,
    published_at TIMESTAMPTZ,
    PRIMARY KEY(registration_id, version),
    FOREIGN KEY(registration_id, version) REFERENCES file_registration_version(registration_id, version)
);

CREATE TABLE contract_route (
    registration_id UUID NOT NULL,
    version INTEGER NOT NULL,
    endpoint_id UUID NOT NULL REFERENCES endpoint(id),
    encryption_key UUID REFERENCES pgp_key(id),
    signing_key UUID REFERENCES pgp_key(id),
    approved_by TEXT,
    PRIMARY KEY(registration_id, version, endpoint_id),
    FOREIGN KEY(registration_id, version) REFERENCES transfer_contract(registration_id, version)
);

ALTER TABLE file_registration ADD COLUMN active_version INTEGER;
ALTER TABLE file_registration ADD CONSTRAINT file_registration_active_contract_fk
    FOREIGN KEY(id, active_version) REFERENCES transfer_contract(registration_id, version);

CREATE TABLE file_run (
    id UUID PRIMARY KEY,
    registration_id UUID NOT NULL,
    version INTEGER NOT NULL,
    mode TEXT NOT NULL CHECK (mode IN ('TEST','LIVE')),
    request_key TEXT NOT NULL,
    filename TEXT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('READY','QUARANTINED')),
    sha256 TEXT NOT NULL,
    blob TEXT,
    issue TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY(registration_id, version) REFERENCES transfer_contract(registration_id, version),
    UNIQUE(registration_id, version, mode, request_key)
);

CREATE TABLE delivery (
    id UUID PRIMARY KEY,
    run_id UUID NOT NULL REFERENCES file_run(id),
    endpoint_id UUID NOT NULL REFERENCES endpoint(id),
    state TEXT NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED','SENDING','RETRY','DELIVERED','DEAD_LETTER','RECONCILE')),
    attempt INTEGER NOT NULL DEFAULT 0,
    due_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease UUID,
    artifact TEXT,
    digest TEXT,
    error TEXT,
    acknowledged_at TIMESTAMPTZ,
    UNIQUE(run_id, endpoint_id)
);

CREATE INDEX delivery_due_idx ON delivery(due_at) WHERE state IN ('QUEUED','RETRY','SENDING');
CREATE INDEX file_run_registration_idx ON file_run(registration_id, version, created_at DESC);

CREATE TABLE audit_event (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    participant_id UUID REFERENCES participant(id),
    entity TEXT NOT NULL,
    detail TEXT NOT NULL
);

CREATE FUNCTION preserve_audit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit events are append-only';
END;
$$;

CREATE TRIGGER audit_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON audit_event
    FOR EACH STATEMENT EXECUTE FUNCTION preserve_audit();

CREATE TABLE notification (
    id UUID PRIMARY KEY,
    participant_id UUID NOT NULL REFERENCES participant(id),
    event_key TEXT NOT NULL UNIQUE,
    message TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    read_at TIMESTAMPTZ
);

CREATE TABLE test_challenge (
    id UUID PRIMARY KEY,
    registration_id UUID NOT NULL,
    version INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL DEFAULT now() + interval '1 hour',
    FOREIGN KEY(registration_id, version) REFERENCES transfer_contract(registration_id, version)
);
