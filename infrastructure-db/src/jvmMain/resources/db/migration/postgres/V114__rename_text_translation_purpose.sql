WITH renamed AS (
    UPDATE ai_runtime_assignments
    SET purpose = 'TEXT_TRANSLATION',
        payload_json = jsonb_set(
            payload_json::jsonb,
            '{purpose}',
            '"TEXT_TRANSLATION"'::jsonb
        )::text
    WHERE purpose = 'LIVE_TRANSLATION'
    RETURNING 1
)
UPDATE runtime_catalog_configuration
SET revision = revision + 1
WHERE EXISTS (SELECT 1 FROM renamed);
