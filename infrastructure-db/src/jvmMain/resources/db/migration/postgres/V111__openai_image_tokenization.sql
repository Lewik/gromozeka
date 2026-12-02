WITH bundled_policies(provider, model_id, policy) AS (
    VALUES
        ('OPENAI', 'gpt-4o', '{"type":"tiles","baseTokens":85,"tokensPerTile":170}'::jsonb),
        ('OPENAI', 'gpt-4o-mini', '{"type":"tiles","baseTokens":2833,"tokensPerTile":5667}'::jsonb),
        ('OPENAI', 'gpt-5.2', '{"type":"patches","multiplierNumerator":6,"multiplierDenominator":5,"maxDimensionPixels":2048,"resizingPatchBudget":6144}'::jsonb),
        ('OPENAI', 'gpt-5.4', '{"type":"patches","multiplierNumerator":6,"multiplierDenominator":5,"maxDimensionPixels":2048,"resizingPatchBudget":2500}'::jsonb),
        ('OPENAI', 'gpt-5.4-mini', '{"type":"patches","multiplierNumerator":6,"multiplierDenominator":5,"maxDimensionPixels":2048,"resizingPatchBudget":2500}'::jsonb),
        ('OPENAI', 'gpt-5.5', '{"type":"patches","multiplierNumerator":6,"multiplierDenominator":5,"maxDimensionPixels":6000,"resizingPatchBudget":10000}'::jsonb),
        ('OPENAI', 'gpt-5.6-sol', '{"type":"patches","multiplierNumerator":6,"multiplierDenominator":5,"maxDimensionPixels":65535}'::jsonb),
        ('OPENAI', 'gpt-5.6-terra', '{"type":"patches","multiplierNumerator":6,"multiplierDenominator":5,"maxDimensionPixels":65535}'::jsonb),
        ('OPENAI', 'gpt-5.6-luna', '{"type":"patches","multiplierNumerator":6,"multiplierDenominator":5,"maxDimensionPixels":65535}'::jsonb)
), upgraded AS (
    UPDATE ai_model_specs AS specs
    SET payload_json = jsonb_set(
        specs.payload_json::jsonb,
        '{imageInputTokenization}',
        bundled_policies.policy,
        true
    )::text
    FROM bundled_policies
    WHERE specs.provider = bundled_policies.provider
      AND specs.model_id = bundled_policies.model_id
      AND COALESCE(specs.payload_json::jsonb -> 'capabilities', '[]'::jsonb) ? 'IMAGE_INPUT'
      AND COALESCE(specs.payload_json::jsonb -> 'imageInputTokenization', 'null'::jsonb) = 'null'::jsonb
    RETURNING 1
)
UPDATE runtime_catalog_configuration
SET revision = revision + 1
WHERE id = 'primary'
  AND EXISTS (SELECT 1 FROM upgraded);
