UPDATE ai_runtime_assignments
SET payload_json = jsonb_set(
    payload_json::jsonb,
    '{purpose}',
    to_jsonb('REALTIME_TRANSCRIPTION'::text),
    false
)::text
WHERE purpose = 'REALTIME_TRANSCRIPTION'
  AND payload_json::jsonb ->> 'purpose' = 'LIVE_TRANSCRIPTION';
