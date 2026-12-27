CREATE TABLE semantic_memory_revision_undos (
    namespace TEXT NOT NULL,
    revision BIGINT NOT NULL,
    undone_at TIMESTAMPTZ NOT NULL,
    actor_user_id TEXT NOT NULL CHECK (actor_user_id <> ''),
    agent_definition_id TEXT CHECK (agent_definition_id <> ''),
    PRIMARY KEY (namespace, revision),
    FOREIGN KEY (namespace, revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE INDEX idx_semantic_memory_revision_undos_at
    ON semantic_memory_revision_undos (namespace, undone_at DESC);
