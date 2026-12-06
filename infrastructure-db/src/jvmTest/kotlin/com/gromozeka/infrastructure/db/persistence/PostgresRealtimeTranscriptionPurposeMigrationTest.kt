package com.gromozeka.infrastructure.db.persistence

import java.sql.Connection
import java.util.UUID
import org.postgresql.ds.PGSimpleDataSource
import kotlin.test.Test
import kotlin.test.assertEquals

class PostgresRealtimeTranscriptionPurposeMigrationTest {
    @Test
    fun `migrations rename the live assignment in both columns and payload`() {
        val url = System.getenv("GROMOZEKA_AI_HTTP_TEST_URL") ?: run {
            println("SKIP: isolated PostgreSQL fixture not configured for realtime transcription migration")
            return
        }
        val source = PGSimpleDataSource().apply {
            setURL(url)
            user = System.getenv("GROMOZEKA_AI_HTTP_TEST_USER") ?: "grz_e_test"
            password = System.getenv("GROMOZEKA_AI_HTTP_TEST_PASSWORD")
        }
        val schema = "realtime_purpose_${UUID.randomUUID().toString().replace("-", "")}"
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
                        sql.execute("INSERT INTO runtime_catalog_configuration VALUES ('primary', 41)")
                        sql.execute(
                            "INSERT INTO ai_runtime_assignments VALUES " +
                                "('LIVE_TRANSCRIPTION', 'soniox-api-stt-rt-v6', " +
                                "'{\"purpose\":\"LIVE_TRANSCRIPTION\",\"selection\":{" +
                                "\"modelConfigurationId\":\"soniox-api-stt-rt-v6\"}}')",
                        )
                    }

                    migrate(connection)

                    assertEquals(
                        listOf(
                            AssignmentRow(
                                purpose = "REALTIME_TRANSCRIPTION",
                                payloadPurpose = "REALTIME_TRANSCRIPTION",
                                modelConfigurationId = "soniox-api-stt-rt-v6",
                                payloadModelConfigurationId = "soniox-api-stt-rt-v6",
                            ),
                        ),
                        assignments(connection),
                    )
                    assertEquals(42, revision(connection))
                }
            } finally {
                admin.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }

    private fun migrate(connection: Connection) = connection.createStatement().use { statement ->
        listOf(
            "db/migration/postgres/V112__rename_realtime_transcription_purpose.sql",
            "db/migration/postgres/V113__repair_realtime_transcription_assignment_payload.sql",
        ).forEach { migration ->
            statement.execute(requireNotNull(javaClass.classLoader.getResource(migration)).readText())
        }
    }

    private fun assignments(connection: Connection): List<AssignmentRow> =
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT purpose, payload_json::jsonb ->> 'purpose', model_configuration_id, " +
                    "payload_json::jsonb #>> '{selection,modelConfigurationId}' " +
                    "FROM ai_runtime_assignments ORDER BY purpose",
            ).use { result ->
                buildList {
                    while (result.next()) {
                        add(AssignmentRow(
                            purpose = result.getString(1),
                            payloadPurpose = result.getString(2),
                            modelConfigurationId = result.getString(3),
                            payloadModelConfigurationId = result.getString(4),
                        ))
                    }
                }
            }
        }

    private fun revision(connection: Connection): Int = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM runtime_catalog_configuration").use {
            it.next()
            it.getInt(1)
        }
    }

    private data class AssignmentRow(
        val purpose: String,
        val payloadPurpose: String,
        val modelConfigurationId: String,
        val payloadModelConfigurationId: String,
    )
}
