CREATE INDEX idx_semantic_memory_frame_role_values_integer
    ON semantic_memory_frame_role_values (namespace, integer_value, frame_id)
    WHERE integer_value IS NOT NULL;

CREATE INDEX idx_semantic_memory_frame_role_values_text
    ON semantic_memory_frame_role_values (namespace, text_value COLLATE "C", frame_id)
    WHERE text_value IS NOT NULL;

DROP INDEX idx_semantic_memory_frames_definition;
CREATE INDEX idx_semantic_memory_frames_definition
    ON semantic_memory_frames (namespace, definition_id, frame_id);

CREATE INDEX idx_semantic_memory_assertions_frame_revision
    ON semantic_memory_assertions (namespace, frame_id, created_in_revision DESC, assertion_id DESC);
