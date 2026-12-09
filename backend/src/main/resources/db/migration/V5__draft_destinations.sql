CREATE TABLE draft_destination (
    registration_id UUID NOT NULL,
    version INTEGER NOT NULL,
    endpoint_id UUID NOT NULL REFERENCES endpoint(id),
    position INTEGER NOT NULL CHECK (position BETWEEN 1 AND 32),
    PRIMARY KEY (registration_id, version, endpoint_id),
    UNIQUE (registration_id, version, position),
    FOREIGN KEY (registration_id, version) REFERENCES file_registration_version(registration_id, version)
);
