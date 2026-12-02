package com.gromozeka.infrastructure.db.persistence

import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.ai.AiModelBehavior
import com.gromozeka.domain.model.ai.AiModelCapability
import com.gromozeka.domain.model.ai.AiModelSpec
import java.sql.Connection
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.postgresql.ds.PGSimpleDataSource
import kotlin.test.Test
import kotlin.test.assertEquals

class PostgresOpenAiImageTokenizationMigrationTest {
    @Test
    fun `migration fills only missing bundled OpenAI image policies and is idempotent`() {
        val url = System.getenv("GROMOZEKA_AI_HTTP_TEST_URL") ?: run {
            println("SKIP: isolated PostgreSQL fixture not configured for OpenAI image-tokenization migration")
            return
        }
        val source = PGSimpleDataSource().apply {
            setURL(url)
            user = System.getenv("GROMOZEKA_AI_HTTP_TEST_USER") ?: "grz_e_test"
            password = System.getenv("GROMOZEKA_AI_HTTP_TEST_PASSWORD")
        }
        val schema = "openai_image_policy_${UUID.randomUUID().toString().replace("-", "")}"
        source.connection.use { admin ->
            admin.createStatement().use { it.execute("CREATE SCHEMA $schema") }
            try {
                source.currentSchema = schema
                source.connection.use { connection ->
                    connection.createStatement().use { sql ->
                        sql.execute("CREATE TABLE ai_model_specs(provider TEXT NOT NULL, model_id TEXT NOT NULL, payload_json TEXT NOT NULL, PRIMARY KEY(provider, model_id))")
                        sql.execute("CREATE TABLE runtime_catalog_configuration(id TEXT PRIMARY KEY, revision BIGINT NOT NULL)")
                        sql.execute("INSERT INTO runtime_catalog_configuration VALUES ('primary', 7), ('secondary', 99)")
                    }

                    val missingTiles = spec("gpt-4o")
                    val explicitNullPatches = spec("gpt-5.6-sol")
                    val explicitPolicy = spec("gpt-5.4").copy(
                        imageInputTokenization = AiModelSpec.ImageInputTokenization.Tiles(1, 2),
                    )
                    val imageDisabled = spec("gpt-5.5", imageInput = false)
                    val gatewayRoute = spec("account/gpt-5.6-sol")
                    val customProvider = spec("gpt-5.6-sol", provider = AiProvider.CUSTOM)
                    val unrelated = spec("private-openai-model")
                    val originals = listOf(
                        missingTiles,
                        explicitNullPatches,
                        explicitPolicy,
                        imageDisabled,
                        gatewayRoute,
                        customProvider,
                        unrelated,
                    ).associateBy { it.provider to it.id }

                    originals.values.forEach { model ->
                        val payload = if (model == explicitNullPatches) {
                            JsonObject(Json.encodeToJsonElement(model).jsonObject +
                                ("imageInputTokenization" to JsonNull)).toString()
                        } else Json.encodeToString(model)
                        connection.prepareStatement("INSERT INTO ai_model_specs VALUES (?, ?, ?)").use { statement ->
                            statement.setString(1, model.provider.name)
                            statement.setString(2, model.id)
                            statement.setString(3, payload)
                            statement.executeUpdate()
                        }
                    }

                    migrate(connection)

                    val expected = originals + mapOf(
                        (missingTiles.provider to missingTiles.id) to missingTiles.copy(
                            imageInputTokenization = AiModelSpec.ImageInputTokenization.Tiles(85, 170),
                        ),
                        (explicitNullPatches.provider to explicitNullPatches.id) to explicitNullPatches.copy(
                            imageInputTokenization = AiModelSpec.ImageInputTokenization.Patches(
                                multiplierNumerator = 6,
                                multiplierDenominator = 5,
                                maxDimensionPixels = 65_535,
                            ),
                        ),
                    )
                    assertEquals(expected, readSpecs(connection))
                    assertEquals(8, revision(connection, "primary"))
                    assertEquals(99, revision(connection, "secondary"))

                    migrate(connection)

                    assertEquals(expected, readSpecs(connection))
                    assertEquals(8, revision(connection, "primary"))
                    assertEquals(99, revision(connection, "secondary"))
                }
            } finally {
                admin.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }

    private fun migrate(connection: Connection) = connection.createStatement().use {
        it.execute(requireNotNull(javaClass.classLoader.getResource(
            "db/migration/postgres/V111__openai_image_tokenization.sql",
        )).readText())
    }

    private fun readSpecs(connection: Connection): Map<Pair<AiProvider, String>, AiModelSpec> =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT payload_json FROM ai_model_specs").use { result ->
                buildMap {
                    while (result.next()) {
                        val model = Json.decodeFromString<AiModelSpec>(result.getString(1))
                        put(model.provider to model.id, model)
                    }
                }
            }
        }

    private fun revision(connection: Connection, id: String) = connection.prepareStatement(
        "SELECT revision FROM runtime_catalog_configuration WHERE id = ?",
    ).use { statement ->
        statement.setString(1, id)
        statement.executeQuery().use {
            it.next()
            it.getInt(1)
        }
    }

    private fun spec(
        id: String,
        provider: AiProvider = AiProvider.OPENAI,
        imageInput: Boolean = true,
    ) = AiModelSpec(
        id = id,
        provider = provider,
        capabilities = buildSet {
            add(AiModelCapability.TEXT_GENERATION)
            if (imageInput) add(AiModelCapability.IMAGE_INPUT)
        },
        limits = AiModelSpec.Limits(AiModelSpec.Limits.TextGeneration(400_000, 128_000)),
        behavior = AiModelBehavior(supportsForcedToolChoice = false),
    )
}
