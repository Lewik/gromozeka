ALTER TABLE semantic_memory_frame_role_values
    ALTER COLUMN entity_id DROP NOT NULL,
    ADD COLUMN text_value TEXT,
    ADD COLUMN integer_value BIGINT,
    ADD CONSTRAINT semantic_memory_frame_role_value_has_one_kind
        CHECK (num_nonnulls(entity_id, text_value, integer_value) = 1),
    ADD CONSTRAINT semantic_memory_frame_role_text_length
        CHECK (char_length(text_value) BETWEEN 1 AND 512);
