-- Use one encoding for new frames and stored role rows. NUL cannot occur in PostgreSQL text,
-- so it separates UTF-8 fields unambiguously. Type tags keep literal and Entity values distinct.
CREATE FUNCTION semantic_memory_frame_content_key(definition_id TEXT, role_values JSONB)
RETURNS BYTEA LANGUAGE SQL IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT convert_to(definition_id, 'UTF8') || '\x00'::bytea || string_agg(
        convert_to(v.role_id, 'UTF8') || '\x00'::bytea || convert_to(CASE
            WHEN v.entity_id IS NOT NULL THEN 'e' || v.entity_id
            WHEN v.text_value IS NOT NULL THEN 't' || v.text_value
            ELSE 'i' || v.integer_value::text
        END, 'UTF8'), '\x00'::bytea ORDER BY v.role_id COLLATE "C", v.ordinal
    )
    FROM jsonb_to_recordset(role_values) AS v(role_id TEXT, ordinal INTEGER, entity_id TEXT, text_value TEXT, integer_value BIGINT)
$$;

CREATE FUNCTION semantic_memory_stored_frame_content_key(bank_namespace TEXT, stored_frame_id TEXT, frame_definition_id TEXT)
RETURNS BYTEA LANGUAGE SQL STABLE STRICT PARALLEL SAFE AS $$
    SELECT semantic_memory_frame_content_key(frame_definition_id, jsonb_agg(jsonb_build_object(
        'role_id', v.role_id, 'ordinal', v.ordinal, 'entity_id', v.entity_id,
        'text_value', v.text_value, 'integer_value', v.integer_value
    )))
    FROM semantic_memory_frame_role_values v
    WHERE v.namespace = bank_namespace AND v.frame_id = stored_frame_id
$$;

ALTER TABLE semantic_memory_frames ADD COLUMN content_fingerprint BYTEA;

UPDATE semantic_memory_frames f
SET content_fingerprint = sha256(semantic_memory_stored_frame_content_key(f.namespace, f.frame_id, f.definition_id));

ALTER TABLE semantic_memory_frames
    ALTER COLUMN content_fingerprint SET NOT NULL,
    ADD CONSTRAINT semantic_memory_frame_fingerprint_length CHECK (octet_length(content_fingerprint) = 32);

CREATE INDEX idx_semantic_memory_frames_content
    ON semantic_memory_frames (namespace, content_fingerprint, created_in_revision, frame_id);
