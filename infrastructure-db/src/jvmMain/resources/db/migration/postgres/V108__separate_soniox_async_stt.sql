DELETE FROM ai_runtime_assignments
WHERE purpose = 'SPEECH_TO_TEXT'
  AND model_configuration_id = 'soniox-api-stt-rt-v6';

UPDATE ai_model_specs
SET payload_json = jsonb_set(
    payload_json::jsonb,
    '{capabilities}',
    COALESCE(payload_json::jsonb -> 'capabilities', '[]'::jsonb) - 'SPEECH_TO_TEXT',
    true
)::text
WHERE provider = 'SONIOX'
  AND model_id = 'stt-rt-v6'
  AND COALESCE(payload_json::jsonb -> 'capabilities', '[]'::jsonb) ? 'SPEECH_TO_TEXT';

UPDATE runtime_catalog_configuration SET revision = revision + 1;
