CREATE TABLE semantic_memory_sources (
    namespace TEXT NOT NULL,
    source_id TEXT NOT NULL,
    content TEXT NOT NULL CHECK (content <> ''),
    locator_kind TEXT,
    locator_external_id TEXT,
    observed_at TIMESTAMPTZ,
    content_fingerprint BYTEA NOT NULL CHECK (octet_length(content_fingerprint) = 32),
    created_in_revision BIGINT NOT NULL,
    PRIMARY KEY (namespace, source_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number),
    CHECK ((locator_kind IS NULL) = (locator_external_id IS NULL))
);

CREATE INDEX idx_semantic_memory_sources_created_revision
    ON semantic_memory_sources (namespace, created_in_revision);

CREATE INDEX idx_semantic_memory_sources_content
    ON semantic_memory_sources (namespace, content_fingerprint, created_in_revision, source_id);

CREATE TABLE semantic_memory_frame_definitions (
    namespace TEXT NOT NULL,
    definition_id TEXT NOT NULL,
    name TEXT NOT NULL CHECK (name <> ''),
    description TEXT NOT NULL CHECK (description <> ''),
    content_fingerprint BYTEA NOT NULL CHECK (octet_length(content_fingerprint) = 32),
    created_in_revision BIGINT NOT NULL,
    PRIMARY KEY (namespace, definition_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE INDEX idx_semantic_memory_frame_definitions_created_revision
    ON semantic_memory_frame_definitions (namespace, created_in_revision);

CREATE INDEX idx_semantic_memory_frame_definitions_content
    ON semantic_memory_frame_definitions (namespace, content_fingerprint, created_in_revision, definition_id);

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

CREATE INDEX idx_semantic_memory_frames_created_revision
    ON semantic_memory_frames (namespace, created_in_revision);

CREATE INDEX idx_semantic_memory_frames_definition
    ON semantic_memory_frames (namespace, definition_id);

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

CREATE INDEX idx_semantic_memory_frame_role_values_definition_role
    ON semantic_memory_frame_role_values (namespace, definition_id, role_id);

CREATE TABLE semantic_memory_assertions (
    namespace TEXT NOT NULL,
    assertion_id TEXT NOT NULL,
    frame_id TEXT NOT NULL,
    source_id TEXT NOT NULL,
    start_offset INTEGER NOT NULL CHECK (start_offset >= 0),
    end_offset INTEGER NOT NULL CHECK (end_offset > start_offset),
    -- The public anchor uses UTF-16. These coordinates let SQL return only the quote.
    quote_start_char INTEGER NOT NULL CHECK (quote_start_char > 0),
    quote_char_length INTEGER NOT NULL CHECK (quote_char_length > 0),
    created_in_revision BIGINT NOT NULL,
    PRIMARY KEY (namespace, assertion_id),
    FOREIGN KEY (namespace, frame_id) REFERENCES semantic_memory_frames (namespace, frame_id),
    FOREIGN KEY (namespace, source_id) REFERENCES semantic_memory_sources (namespace, source_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE INDEX idx_semantic_memory_assertions_created_revision
    ON semantic_memory_assertions (namespace, created_in_revision);

CREATE INDEX idx_semantic_memory_assertions_source
    ON semantic_memory_assertions (namespace, source_id);

CREATE INDEX idx_semantic_memory_assertions_evidence
    ON semantic_memory_assertions (namespace, frame_id, source_id, start_offset, end_offset, created_in_revision, assertion_id);

-- One entry per Entity referenced by an Assertion's Frame, with the Assertion's visibility interval.
CREATE TABLE semantic_memory_entity_assertions (
    namespace TEXT NOT NULL,
    assertion_id TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    from_revision BIGINT NOT NULL,
    to_revision BIGINT CHECK (to_revision > from_revision),
    PRIMARY KEY (namespace, assertion_id, entity_id),
    FOREIGN KEY (namespace, assertion_id) REFERENCES semantic_memory_assertions (namespace, assertion_id) ON DELETE CASCADE,
    FOREIGN KEY (namespace, entity_id) REFERENCES semantic_memory_entities (namespace, entity_id),
    FOREIGN KEY (namespace, from_revision) REFERENCES semantic_memory_revisions (namespace, number),
    FOREIGN KEY (namespace, to_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE INDEX idx_semantic_memory_entity_assertions_page
    ON semantic_memory_entity_assertions (namespace, entity_id, from_revision DESC, assertion_id DESC);

CREATE INDEX idx_semantic_memory_entity_assertions_open_page
    ON semantic_memory_entity_assertions (namespace, entity_id, from_revision DESC, assertion_id DESC)
    WHERE to_revision IS NULL;

CREATE INDEX idx_semantic_memory_entity_assertions_closed_revision
    ON semantic_memory_entity_assertions (namespace, to_revision) WHERE to_revision IS NOT NULL;
