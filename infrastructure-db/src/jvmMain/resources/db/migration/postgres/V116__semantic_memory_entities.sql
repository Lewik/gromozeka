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

CREATE INDEX idx_semantic_memory_entities_created_revision
    ON semantic_memory_entities (namespace, created_in_revision);

CREATE TABLE semantic_memory_entity_names (
    namespace TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    name_slot SMALLINT NOT NULL CHECK (name_slot BETWEEN 0 AND 10),
    display_name TEXT NOT NULL CHECK (display_name <> '' AND display_name = btrim(display_name)),
    name_key TEXT COLLATE "C" NOT NULL CHECK (name_key <> ''),
    from_revision BIGINT NOT NULL,
    to_revision BIGINT CHECK (to_revision > from_revision),
    PRIMARY KEY (namespace, entity_id, name_slot, from_revision),
    FOREIGN KEY (namespace, entity_id) REFERENCES semantic_memory_entities (namespace, entity_id),
    FOREIGN KEY (namespace, from_revision) REFERENCES semantic_memory_revisions (namespace, number),
    FOREIGN KEY (namespace, to_revision) REFERENCES semantic_memory_revisions (namespace, number)
);

CREATE INDEX idx_semantic_memory_entity_names_from_revision
    ON semantic_memory_entity_names (namespace, from_revision);

CREATE INDEX idx_semantic_memory_entity_names_closed_revision
    ON semantic_memory_entity_names (namespace, to_revision) WHERE to_revision IS NOT NULL;

CREATE UNIQUE INDEX idx_semantic_memory_entity_names_open_slot
    ON semantic_memory_entity_names (namespace, entity_id, name_slot) WHERE to_revision IS NULL;

-- Slot zero holds the canonical name. The lookup indexes use a fixed-width key even for long folded names.
-- Queries also compare the full name key, so a hash collision cannot match the wrong name.
CREATE INDEX idx_semantic_memory_entity_names_lookup
    ON semantic_memory_entity_names (namespace, md5(name_key), (name_slot = 0) DESC, entity_id COLLATE "C", from_revision DESC);

CREATE INDEX idx_semantic_memory_entity_names_open_lookup
    ON semantic_memory_entity_names (namespace, md5(name_key), (name_slot = 0) DESC, entity_id COLLATE "C")
    WHERE to_revision IS NULL;
