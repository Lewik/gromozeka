package com.gromozeka.infrastructure.db.persistence

import java.util.UUID
import org.postgresql.ds.PGSimpleDataSource
import kotlin.test.Test
import kotlin.test.assertEquals

class PostgresTextTranslationPurposeMigrationTest {
    @Test
    fun `migration renames the assignment column and payload`() {
        val url = System.getenv("GROMOZEKA_AI_HTTP_TEST_URL") ?: run {
            println("SKIP: isolated PostgreSQL fixture not configured for text translation migration")
            return
        }
        val source = PGSimpleDataSource().apply {
            setURL(url)
            user = System.getenv("GROMOZEKA_AI_HTTP_TEST_USER") ?: "grz_e_test"
            password = System.getenv("GROMOZEKA_AI_HTTP_TEST_PASSWORD")
        }
        val schema = "text_translation_purpose_${UUID.randomUUID().toString().replace("-", "")}"
        source.connection.use { admin ->
            admin.createStatement().use { it.execute("CREATE SCHEMA $schema") }
            try {
                source.currentSchema = schema
                source.connection.use { connection ->
                    connection.createStatement().use { sql ->
                        sql.execute(
                            "CREATE TABLE ai_runtime_assignments(" +
                                "purpose TEXT PRIMARY KEY, model_configuration_id TEXT NOT NULL, " +
                                "payload_json TEXT NOT NULL)",
                        )
                        sql.execute(
                            "CREATE TABLE runtime_catalog_configuration(" +
                                "id TEXT PRIMARY KEY, revision BIGINT NOT NULL)",
                        )
                        sql.execute("INSERT INTO runtime_catalog_configuration VALUES ('primary', 73)")
                        sql.execute(
                            "INSERT INTO ai_runtime_assignments VALUES " +
                                "('LIVE_TRANSLATION', 'openai-api-gpt-5.4-mini', " +
                                "'{\"purpose\":\"LIVE_TRANSLATION\",\"selection\":{" +
                                "\"modelConfigurationId\":\"openai-api-gpt-5.4-mini\"}}')",
                        )
                    }

                    connection.createStatement().use { statement ->
                        statement.execute(requireNotNull(javaClass.classLoader.getResource(
                            "db/migration/postgres/V114__rename_text_translation_purpose.sql",
                        )).readText())
                    }

                    connection.createStatement().use { statement ->
                        statement.executeQuery(
                            "SELECT purpose, payload_json::jsonb ->> 'purpose' " +
                                "FROM ai_runtime_assignments",
                        ).use { result ->
                            result.next()
                            assertEquals("TEXT_TRANSLATION", result.getString(1))
                            assertEquals("TEXT_TRANSLATION", result.getString(2))
                        }
                        statement.executeQuery(
                            "SELECT revision FROM runtime_catalog_configuration",
                        ).use { result ->
                            result.next()
                            assertEquals(74, result.getInt(1))
                        }
                    }
                }
            } finally {
                admin.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}
