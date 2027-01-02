-- Definitions are immutable. They share the Frame model generation without appearing in the Frame candidate index.
CREATE TABLE semantic_memory_frame_definition_search_vectors (
    namespace TEXT NOT NULL,
    generation BIGINT NOT NULL,
    definition_id TEXT NOT NULL,
    embedding halfvec NOT NULL,
    PRIMARY KEY (namespace, definition_id),
    FOREIGN KEY (namespace, generation) REFERENCES semantic_memory_frame_search_banks (namespace, generation) ON DELETE CASCADE,
    FOREIGN KEY (namespace, definition_id) REFERENCES semantic_memory_frame_definitions (namespace, definition_id) ON DELETE CASCADE
);
