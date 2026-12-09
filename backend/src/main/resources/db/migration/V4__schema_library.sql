CREATE TABLE schema_document (
    id UUID PRIMARY KEY,
    owner_subject TEXT NOT NULL,
    current_version INTEGER NOT NULL CHECK (current_version > 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE schema_document_version (
    schema_id UUID NOT NULL REFERENCES schema_document(id),
    version INTEGER NOT NULL CHECK (version > 0),
    definition JSONB NOT NULL CHECK (jsonb_typeof(definition) = 'object'),
    created_by TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (schema_id, version)
);

ALTER TABLE schema_document
    ADD CONSTRAINT schema_document_current_version_fk
    FOREIGN KEY (id, current_version) REFERENCES schema_document_version(schema_id, version)
    DEFERRABLE INITIALLY DEFERRED;

CREATE INDEX schema_document_owner_idx ON schema_document(owner_subject, updated_at DESC);
