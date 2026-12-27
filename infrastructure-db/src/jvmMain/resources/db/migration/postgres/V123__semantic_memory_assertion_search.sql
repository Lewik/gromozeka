CREATE TABLE semantic_memory_assertion_search_banks (
    namespace TEXT PRIMARY KEY,
    generation BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    configuration_id TEXT NOT NULL,
    connection_id TEXT NOT NULL,
    provider_model_id TEXT NOT NULL,
    dimensions INTEGER NOT NULL CHECK (dimensions BETWEEN 1 AND 4000),
    UNIQUE (namespace, generation)
);

CREATE TABLE semantic_memory_assertion_search_items (
    namespace TEXT NOT NULL,
    assertion_id TEXT NOT NULL,
    indexed_generation BIGINT NOT NULL DEFAULT 0 CHECK (indexed_generation >= 0),
    PRIMARY KEY (namespace, assertion_id),
    FOREIGN KEY (namespace, assertion_id) REFERENCES semantic_memory_assertions (namespace, assertion_id) ON DELETE CASCADE
);

CREATE INDEX idx_semantic_assertion_search_pending
    ON semantic_memory_assertion_search_items (namespace, indexed_generation, assertion_id);

CREATE TABLE semantic_memory_assertion_search_vectors (
    generation BIGINT NOT NULL,
    namespace TEXT NOT NULL,
    assertion_id TEXT NOT NULL,
    embedding halfvec NOT NULL,
    PRIMARY KEY (generation, assertion_id),
    FOREIGN KEY (namespace, generation) REFERENCES semantic_memory_assertion_search_banks (namespace, generation),
    FOREIGN KEY (namespace, assertion_id) REFERENCES semantic_memory_assertion_search_items (namespace, assertion_id) ON DELETE CASCADE
) PARTITION BY LIST (generation);

CREATE INDEX idx_semantic_assertion_search_vector_item
    ON semantic_memory_assertion_search_vectors (namespace, assertion_id);

-- Store only active Assertion IDs at publication; never wait for a model in the memory transaction.
INSERT INTO semantic_memory_assertion_search_items (namespace, assertion_id)
SELECT a.namespace, a.assertion_id FROM semantic_memory_assertions a
WHERE NOT EXISTS (
    SELECT 1 FROM semantic_memory_assertion_changes c
    WHERE c.namespace = a.namespace AND c.target_assertion_id = a.assertion_id
);

CREATE FUNCTION semantic_memory_search_publish_assertion() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    INSERT INTO semantic_memory_assertion_search_items (namespace, assertion_id)
    VALUES (NEW.namespace, NEW.assertion_id);
    RETURN NEW;
END;
$$;

CREATE TRIGGER semantic_memory_search_publish_assertion
    AFTER INSERT ON semantic_memory_assertions
    FOR EACH ROW EXECUTE FUNCTION semantic_memory_search_publish_assertion();

CREATE FUNCTION semantic_memory_search_follow_assertion_change() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        DELETE FROM semantic_memory_assertion_search_items
        WHERE namespace = NEW.namespace AND assertion_id = NEW.target_assertion_id;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Active Assertion must have a search item';
        END IF;
        RETURN NEW;
    END IF;
    INSERT INTO semantic_memory_assertion_search_items (namespace, assertion_id)
    VALUES (OLD.namespace, OLD.target_assertion_id);
    RETURN OLD;
END;
$$;

-- Undo deletes the change and reopens its target. A retracted vector is never reused by accident.
CREATE TRIGGER semantic_memory_search_follow_assertion_change
    AFTER INSERT OR DELETE ON semantic_memory_assertion_changes
    FOR EACH ROW EXECUTE FUNCTION semantic_memory_search_follow_assertion_change();
