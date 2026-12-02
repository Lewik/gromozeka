WITH renamed AS (
    UPDATE ai_runtime_assignments
    SET purpose = 'REALTIME_TRANSCRIPTION'
    WHERE purpose = 'LIVE_TRANSCRIPTION'
    RETURNING 1
)
UPDATE runtime_catalog_configuration
SET revision = revision + 1
WHERE EXISTS (SELECT 1 FROM renamed);
