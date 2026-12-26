ALTER TABLE runtime_catalog_configuration
    ADD COLUMN live_voice_defaults_applied BOOLEAN NOT NULL DEFAULT FALSE;
