CREATE TABLE semantic_memory_sources (
    namespace TEXT NOT NULL,
    source_id TEXT NOT NULL,
    content TEXT NOT NULL CHECK (content <> ''),
    locator_kind TEXT,
    locator_external_id TEXT,
    observed_at TIMESTAMPTZ,
    created_in_revision BIGINT NOT NULL,
    PRIMARY KEY (namespace, source_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number),
    CHECK ((locator_kind IS NULL) = (locator_external_id IS NULL))
);

CREATE TABLE semantic_memory_frame_definitions (
    namespace TEXT NOT NULL,
    definition_id TEXT NOT NULL,
    name TEXT NOT NULL CHECK (name <> ''),
    description TEXT NOT NULL CHECK (description <> ''),
    created_in_revision BIGINT NOT NULL,
    PRIMARY KEY (namespace, definition_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE TABLE semantic_memory_frame_definition_roles (
    namespace TEXT NOT NULL,
    definition_id TEXT NOT NULL,
    role_id TEXT NOT NULL CHECK (role_id <> ''),
    description TEXT NOT NULL CHECK (description <> ''),
    PRIMARY KEY (namespace, definition_id, role_id),
    FOREIGN KEY (namespace, definition_id) REFERENCES semantic_memory_frame_definitions (namespace, definition_id)
);

CREATE TABLE semantic_memory_frames (
    namespace TEXT NOT NULL,
    frame_id TEXT NOT NULL,
    definition_id TEXT NOT NULL,
    created_in_revision BIGINT NOT NULL,
    PRIMARY KEY (namespace, frame_id),
    UNIQUE (namespace, frame_id, definition_id),
    FOREIGN KEY (namespace, definition_id) REFERENCES semantic_memory_frame_definitions (namespace, definition_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE TABLE semantic_memory_frame_role_values (
    namespace TEXT NOT NULL,
    frame_id TEXT NOT NULL,
    definition_id TEXT NOT NULL,
    role_id TEXT NOT NULL,
    ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
    entity_id TEXT NOT NULL,
    PRIMARY KEY (namespace, frame_id, role_id, ordinal),
    UNIQUE (namespace, frame_id, role_id, entity_id),
    FOREIGN KEY (namespace, frame_id, definition_id) REFERENCES semantic_memory_frames (namespace, frame_id, definition_id),
    FOREIGN KEY (namespace, definition_id, role_id) REFERENCES semantic_memory_frame_definition_roles (namespace, definition_id, role_id),
    FOREIGN KEY (namespace, entity_id) REFERENCES semantic_memory_entities (namespace, entity_id)
);

CREATE INDEX idx_semantic_memory_frame_role_values_entity ON semantic_memory_frame_role_values (namespace, entity_id, frame_id);

CREATE TABLE semantic_memory_assertions (
    namespace TEXT NOT NULL,
    assertion_id TEXT NOT NULL,
    frame_id TEXT NOT NULL,
    source_id TEXT NOT NULL,
    start_offset INTEGER NOT NULL CHECK (start_offset >= 0),
    end_offset INTEGER NOT NULL CHECK (end_offset > start_offset),
    created_in_revision BIGINT NOT NULL,
    PRIMARY KEY (namespace, assertion_id),
    FOREIGN KEY (namespace, frame_id) REFERENCES semantic_memory_frames (namespace, frame_id),
    FOREIGN KEY (namespace, source_id) REFERENCES semantic_memory_sources (namespace, source_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE INDEX idx_semantic_memory_assertions_frame ON semantic_memory_assertions (namespace, frame_id, created_in_revision DESC);
