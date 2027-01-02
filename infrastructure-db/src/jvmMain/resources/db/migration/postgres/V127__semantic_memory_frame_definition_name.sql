CREATE INDEX idx_semantic_memory_frame_definitions_name
    ON semantic_memory_frame_definitions (namespace, name COLLATE "C", created_in_revision, definition_id);
