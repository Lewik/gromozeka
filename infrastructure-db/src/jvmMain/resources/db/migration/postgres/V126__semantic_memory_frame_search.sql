CREATE TABLE semantic_memory_frame_search_banks (
    namespace TEXT PRIMARY KEY,
    generation BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    configuration_id TEXT NOT NULL,
    connection_id TEXT NOT NULL,
    provider_model_id TEXT NOT NULL,
    dimensions INTEGER NOT NULL CHECK (dimensions BETWEEN 1 AND 4000),
    UNIQUE (namespace, generation)
);

CREATE TABLE semantic_memory_frame_search_items (
    namespace TEXT NOT NULL,
    frame_id TEXT NOT NULL,
    indexed_generation BIGINT NOT NULL CHECK (indexed_generation >= 0),
    PRIMARY KEY (namespace, frame_id),
    FOREIGN KEY (namespace, frame_id) REFERENCES semantic_memory_frames (namespace, frame_id) ON DELETE CASCADE
);

CREATE INDEX idx_semantic_frame_search_coverage
    ON semantic_memory_frame_search_items (namespace, indexed_generation, frame_id);

CREATE TABLE semantic_memory_frame_search_vectors (
    generation BIGINT NOT NULL,
    namespace TEXT NOT NULL,
    frame_id TEXT NOT NULL,
    embedding halfvec NOT NULL,
    PRIMARY KEY (generation, frame_id),
    FOREIGN KEY (namespace, generation) REFERENCES semantic_memory_frame_search_banks (namespace, generation),
    FOREIGN KEY (namespace, frame_id) REFERENCES semantic_memory_frame_search_items (namespace, frame_id) ON DELETE CASCADE
) PARTITION BY LIST (generation);

CREATE INDEX idx_semantic_frame_search_vector_item
    ON semantic_memory_frame_search_vectors (namespace, frame_id);

-- Existing Frames remain readable; an explicit reindex supplies their vectors.
INSERT INTO semantic_memory_frame_search_items (namespace, frame_id, indexed_generation)
SELECT DISTINCT a.namespace, a.frame_id, 0
FROM semantic_memory_assertion_search_items i
JOIN semantic_memory_assertions a USING (namespace, assertion_id);
