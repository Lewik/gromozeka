CREATE TABLE semantic_memory_assertion_changes (
    namespace TEXT NOT NULL,
    target_assertion_id TEXT NOT NULL,
    created_in_revision BIGINT NOT NULL,
    replacement_assertion_id TEXT,
    source_id TEXT,
    start_offset INTEGER,
    end_offset INTEGER,
    PRIMARY KEY (namespace, target_assertion_id),
    FOREIGN KEY (namespace, target_assertion_id) REFERENCES semantic_memory_assertions (namespace, assertion_id),
    FOREIGN KEY (namespace, replacement_assertion_id) REFERENCES semantic_memory_assertions (namespace, assertion_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number),
    FOREIGN KEY (namespace, source_id) REFERENCES semantic_memory_sources (namespace, source_id),
    CHECK (replacement_assertion_id <> target_assertion_id),
    CHECK (replacement_assertion_id IS NULL OR source_id IS NULL),
    CHECK (
        (source_id IS NULL AND start_offset IS NULL AND end_offset IS NULL) OR
        (source_id IS NOT NULL AND start_offset IS NOT NULL AND end_offset IS NOT NULL
            AND start_offset >= 0 AND end_offset > start_offset)
    )
);

CREATE INDEX idx_semantic_memory_assertion_changes_created_revision
    ON semantic_memory_assertion_changes (namespace, created_in_revision);

CREATE INDEX idx_semantic_memory_assertion_changes_replacement
    ON semantic_memory_assertion_changes (namespace, replacement_assertion_id) WHERE replacement_assertion_id IS NOT NULL;

CREATE INDEX idx_semantic_memory_assertion_changes_source
    ON semantic_memory_assertion_changes (namespace, source_id) WHERE source_id IS NOT NULL;
