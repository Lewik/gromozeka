package com.gromozeka.infrastructure.db.persistence

import java.sql.Connection
import java.util.UUID
import org.postgresql.ds.PGSimpleDataSource
import kotlin.test.Test
import kotlin.test.assertEquals

class PostgresRealtimeTranscriptionPurposeMigrationTest {
    @Test
    fun `migration renames the live assignment without changing its model`() {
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
                                "('LIVE_TRANSCRIPTION', 'soniox-api-stt-rt-v6', '{}')",
                        )
                    }

                    migrate(connection)

                    assertEquals(
                        mapOf("REALTIME_TRANSCRIPTION" to "soniox-api-stt-rt-v6"),
                        assignments(connection),
                    )
                    assertEquals(42, revision(connection))
                }
            } finally {
                admin.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }

    private fun migrate(connection: Connection) = connection.createStatement().use {
        it.execute(requireNotNull(javaClass.classLoader.getResource(
            "db/migration/postgres/V112__rename_realtime_transcription_purpose.sql",
        )).readText())
    }

    private fun assignments(connection: Connection): Map<String, String> =
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT purpose, model_configuration_id FROM ai_runtime_assignments",
            ).use { result ->
                buildMap {
                    while (result.next()) put(result.getString(1), result.getString(2))
                }
            }
        }

    private fun revision(connection: Connection): Int = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM runtime_catalog_configuration").use {
            it.next()
            it.getInt(1)
        }
    }
}
