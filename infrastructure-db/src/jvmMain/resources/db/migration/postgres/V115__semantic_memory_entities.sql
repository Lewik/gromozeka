CREATE TABLE semantic_memory_revisions (
    namespace TEXT NOT NULL CHECK (namespace <> ''),
    number BIGINT NOT NULL CHECK (number > 0),
    recorded_at TIMESTAMPTZ NOT NULL,
    actor_user_id TEXT NOT NULL CHECK (actor_user_id <> ''),
    agent_definition_id TEXT CHECK (agent_definition_id <> ''),
    PRIMARY KEY (namespace, number)
);

CREATE INDEX idx_semantic_memory_revisions_recorded_at
    ON semantic_memory_revisions (namespace, recorded_at DESC, number DESC);

CREATE TABLE semantic_memory_entities (
    namespace TEXT NOT NULL,
    entity_id TEXT NOT NULL CHECK (entity_id <> '' AND entity_id = btrim(entity_id)),
    created_in_revision BIGINT NOT NULL,
    PRIMARY KEY (namespace, entity_id),
    FOREIGN KEY (namespace, created_in_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE TABLE semantic_memory_entity_versions (
    namespace TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    canonical_name TEXT NOT NULL CHECK (canonical_name <> '' AND canonical_name = btrim(canonical_name)),
    aliases TEXT[] NOT NULL CHECK (cardinality(aliases) <= 64),
    canonical_name_key TEXT NOT NULL CHECK (canonical_name_key <> ''),
    alias_keys TEXT[] NOT NULL CHECK (cardinality(alias_keys) = cardinality(aliases)),
    from_revision BIGINT NOT NULL,
    to_revision BIGINT CHECK (to_revision > from_revision),
    PRIMARY KEY (namespace, entity_id, from_revision),
    FOREIGN KEY (namespace, entity_id) REFERENCES semantic_memory_entities (namespace, entity_id),
    FOREIGN KEY (namespace, from_revision) REFERENCES semantic_memory_revisions (namespace, number),
    FOREIGN KEY (namespace, to_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE UNIQUE INDEX idx_semantic_memory_entity_versions_current
    ON semantic_memory_entity_versions (namespace, entity_id) WHERE to_revision IS NULL;

CREATE FUNCTION semantic_memory_entities_at(bank_namespace TEXT, bank_revision BIGINT)
RETURNS TABLE (
    namespace TEXT,
    entity_id TEXT,
    created_in_revision BIGINT,
    created_at TIMESTAMPTZ,
    canonical_name TEXT,
    aliases TEXT[],
    canonical_name_key TEXT,
    alias_keys TEXT[],
    from_revision BIGINT
)
LANGUAGE SQL STABLE
AS $$
    SELECT e.namespace, e.entity_id, e.created_in_revision, created.recorded_at,
           v.canonical_name, v.aliases, v.canonical_name_key, v.alias_keys, v.from_revision
    FROM semantic_memory_entities e
    JOIN semantic_memory_entity_versions v USING (namespace, entity_id)
    JOIN semantic_memory_revisions created
      ON created.namespace = e.namespace AND created.number = e.created_in_revision
    WHERE e.namespace = bank_namespace
      AND v.from_revision <= bank_revision
      AND (v.to_revision IS NULL OR bank_revision < v.to_revision);
$$;
