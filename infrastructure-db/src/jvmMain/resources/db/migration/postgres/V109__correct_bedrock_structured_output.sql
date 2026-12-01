DELETE FROM ai_runtime_assignments
WHERE purpose = 'LIVE_TRANSLATION'
  AND model_configuration_id = 'bedrock-sonnet-4';

UPDATE ai_model_specs
SET payload_json = jsonb_set(
    payload_json::jsonb,
    '{capabilities}',
    COALESCE(payload_json::jsonb -> 'capabilities', '[]'::jsonb) - 'STRUCTURED_OUTPUT',
    true
)::text
WHERE provider = 'ANTHROPIC'
  AND model_id IN (
      'anthropic.claude-sonnet-4-20250514-v1:0',
      'anthropic.claude-3-5-sonnet-20241022-v2:0'
  )
  AND COALESCE(payload_json::jsonb -> 'capabilities', '[]'::jsonb) ? 'STRUCTURED_OUTPUT';

UPDATE runtime_catalog_configuration SET revision = revision + 1;
