CREATE TABLE participant (
    id UUID PRIMARY KEY,
    name TEXT NOT NULL,
    owner TEXT NOT NULL,
    type TEXT NOT NULL CHECK (type IN ('Internal', 'External')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE file_registration (
    id UUID PRIMARY KEY,
    participant_id UUID NOT NULL REFERENCES participant (id),
    current_version INTEGER NOT NULL CHECK (current_version > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE file_registration_version (
    registration_id UUID NOT NULL REFERENCES file_registration (id),
    version INTEGER NOT NULL CHECK (version > 0),
    name TEXT NOT NULL,
    destinations TEXT[] NOT NULL CHECK (cardinality(destinations) > 0),
    fields TEXT[] NOT NULL CHECK (cardinality(fields) > 0),
    status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status = 'DRAFT'),
    PRIMARY KEY (registration_id, version)
);

ALTER TABLE file_registration
    ADD CONSTRAINT file_registration_current_version_fk
    FOREIGN KEY (id, current_version) REFERENCES file_registration_version (registration_id, version)
    DEFERRABLE INITIALLY DEFERRED;
