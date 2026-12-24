package com.gromozeka.application.service

import com.gromozeka.domain.model.AppMode
import com.gromozeka.domain.model.SecretRef
import com.gromozeka.domain.model.Settings
import com.gromozeka.domain.model.KeyboardShortcutValidator
import com.gromozeka.domain.model.KeyboardShortcutValidationSeverity
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.domain.model.UserProfile
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.service.DeclarativeStateChangePublisher
import com.gromozeka.domain.service.DeclarativeStateKey
import com.gromozeka.domain.service.NoOpDeclarativeStateChangePublisher
import jakarta.annotation.PostConstruct
import klog.KLoggers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.io.File
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.Path

@Service
class SettingsService(
    private val stateChanges: DeclarativeStateChangePublisher = NoOpDeclarativeStateChangePublisher,
) : com.gromozeka.domain.service.SettingsService {

    private val log = KLoggers.logger("SettingsService")

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    override val mode: AppMode = determineMode()

    val gromozekaHome: File = determineGromozekaHome()

    override val runtimeEnabledAiConnectionIds: Set<AiConnection.Id> =
        configuredRuntimeEnabledAiConnectionIds()

    @Value("\${logging.file.path}")
    private lateinit var logPath: String

    private val settingsFile: File = File(gromozekaHome, "settings.json")

    private val _settingsFlow = MutableStateFlow(Settings())
    override val settingsFlow: StateFlow<Settings> = _settingsFlow.asStateFlow()

    override val userProfile get() = settings.userProfile
    override val userDeviceSettings get() = settings.userDeviceSettings
    override val homeDirectory: String get() = gromozekaHome.absolutePath

    override fun resolveSecret(secretRef: SecretRef?): String? = when (secretRef) {
        null -> null
        is SecretRef.Inline -> secretRef.value
        is SecretRef.EnvironmentVariable -> System.getenv(secretRef.name)?.takeIf { it.isNotBlank() }
        is SecretRef.File -> readSecretFile(secretRef.path)
    }

    @PostConstruct
    fun initialize() {
        if (gromozekaHome.mkdirs()) {
            log.info("Created gromozeka home directory: ${gromozekaHome.absolutePath}")
        }

        _settingsFlow.value = loadSettings()

        log.info("Initialized with mode: ${mode.name}")
        log.info("Gromozeka home: ${gromozekaHome.absolutePath}")
        if (runtimeEnabledAiConnectionIds.isNotEmpty()) {
            log.info(
                "Runtime-enabled AI connections: " +
                    runtimeEnabledAiConnectionIds.joinToString { it.value }
            )
        }
    }

    private fun determineMode(): AppMode {
        val modeEnv = System.getProperty("GROMOZEKA_MODE")
            ?: System.getenv("GROMOZEKA_MODE")
        log.info("Configured GROMOZEKA_MODE = $modeEnv")

        return when (modeEnv?.lowercase()) {
            "dev", "development" -> AppMode.DEV
            "test", "e2e" -> AppMode.TEST
            "prod", "production" -> AppMode.PRODUCTION
            null -> AppMode.PRODUCTION
            else -> throw IllegalArgumentException("GROMOZEKA_MODE value '$modeEnv' not supported")
        }
    }

    private fun determineGromozekaHome(): File {
        val customPath = System.getProperty("GROMOZEKA_HOME")
            ?: System.getenv("GROMOZEKA_HOME")

        return when {
            customPath != null -> {
                val customDir = File(customPath)
                log.info("Using custom gromozeka home: ${customDir.absolutePath}")
                customDir
            }

            mode == AppMode.DEV -> {
                val projectRoot = System.getProperty("gromozeka.project.root")
                    ?: error(
                        "DEV mode requires 'gromozeka.project.root' system property. " +
                            "Ensure application is started via Gradle."
                    )

                val devDataDir = File(projectRoot, "dev-data/client/.gromozeka")
                log.info("DEV mode - project root: $projectRoot")
                log.info("DEV mode - using dev-data: ${devDataDir.absolutePath}")
                devDataDir
            }

            mode == AppMode.TEST -> {
                val testDir = File("build/test-data/.gromozeka")
                log.info("TEST mode - using test data directory: ${testDir.absolutePath}")
                testDir
            }

            else -> {
                val prodDir = File(System.getProperty("user.home"), ".gromozeka")
                log.info("PROD mode - using user home directory: ${prodDir.absolutePath}")
                prodDir
            }
        }
    }

    private fun loadSettings(): Settings = if (settingsFile.exists()) {
        val source = settingsFile.absolutePath
        val content = try {
            settingsFile.readText()
        } catch (error: Exception) {
            throw IllegalStateException("Failed to read settings from $source: ${error.message}", error)
        }
        val decoded = decodeSettingsWithMigration(content, source)
        decoded.settings.also { settings ->
            if (decoded.migrated) {
                settingsFile.writeText(json.encodeToString(settings))
                log.info("Migrated settings file: $source")
            }
        }
    } else {
        log.info("Settings file not found, creating defaults")
        createDefaultSettings()
    }

    internal fun decodeSettings(content: String, source: String): Settings =
        decodeSettingsWithMigration(content, source).settings

    private fun decodeSettingsWithMigration(content: String, source: String): DecodedSettings = try {
        val migration = migrateSettings(content)
        DecodedSettings(
            settings = json.decodeFromString<Settings>(migration.content).also(::validateSettings),
            migrated = migration.changed,
        )
    } catch (error: Exception) {
        throw IllegalStateException("Failed to load settings from $source: ${error.message}", error)
    }

    private fun migrateSettings(content: String): SettingsMigration {
        val root = json.parseToJsonElement(content).jsonObject
        val profile = root["userProfile"]?.jsonObject ?: return SettingsMigration(content, false)
        var migratedProfile = profile
        var changed = false

        profile["keyboardShortcuts"]?.jsonObject?.let { shortcuts ->
            shortcuts["bindings"]?.jsonArray?.let { bindings ->
                val retained = bindings.filterNot { binding ->
                    binding.jsonObject["action"]?.jsonPrimitive?.content == REMOVED_LIVE_VOICE_SHORTCUT_ACTION
                }
                if (retained.size != bindings.size) {
                    migratedProfile = JsonObject(migratedProfile + (
                        "keyboardShortcuts" to JsonObject(shortcuts + ("bindings" to JsonArray(retained)))
                    ))
                    changed = true
                }
            }
        }

        migratedProfile["speechSettings"]?.jsonObject?.let { speechSettings ->
            speechSettings["speechToText"]?.jsonObject?.let { speechToText ->
                speechToText["engine"]?.jsonPrimitive?.content?.let { legacyEngine ->
                    val backend = when (legacyEngine) {
                        "OPENAI_API" -> UserProfile.SpeechSettings.SpeechToText.Backend.CONFIGURED_MODEL.name
                        "LOCAL_WHISPER" -> UserProfile.SpeechSettings.SpeechToText.Backend.LOCAL_WHISPER.name
                        else -> error("Unknown legacy speech-to-text engine: $legacyEngine")
                    }
                    val migratedSpeechToText = JsonObject(
                        speechToText.filterKeys { it != "engine" } + ("backend" to JsonPrimitive(backend))
                    )
                    val migratedSpeechSettings = JsonObject(
                        speechSettings + ("speechToText" to migratedSpeechToText)
                    )
                    migratedProfile = JsonObject(
                        migratedProfile + ("speechSettings" to migratedSpeechSettings)
                    )
                    changed = true
                }
            }
        }

        if (!changed) return SettingsMigration(content, false)
        return SettingsMigration(
            JsonObject(root + ("userProfile" to migratedProfile)).toString(),
            true,
        )
    }

    private data class SettingsMigration(val content: String, val changed: Boolean)
    private data class DecodedSettings(val settings: Settings, val migrated: Boolean)

    private fun createDefaultSettings(): Settings {
        val defaults = Settings(
            userProfile = UserProfile(
                speechSettings = UserProfile.SpeechSettings(
                    speechToText = UserProfile.SpeechSettings.SpeechToText(enabled = true),
                    textToSpeech = UserProfile.SpeechSettings.TextToSpeech(enabled = true),
                ),
            ),
            userDeviceSettings = UserDeviceSettings.Desktop(
                uiSettings = UserDeviceSettings.UiSettings(),
                voiceInputSettings = UserDeviceSettings.VoiceInputSettings(autoSend = true),
            ),
        )

        settingsFile.writeText(json.encodeToString(defaults))
        log.info("Created default settings file: ${settingsFile.absolutePath}")

        return defaults
    }

    override fun saveSettings(settings: Settings) {
        validateSettings(settings)
        settingsFile.writeText(json.encodeToString(settings))
        _settingsFlow.value = settings
        stateChanges.publish(DeclarativeStateKey.settings, DeclarativeStateKey.quickTextActions)
        log.info("Settings saved to: ${settingsFile.absolutePath}")
    }

    override fun saveSettings(block: Settings.() -> Settings) {
        val updated = settings.block()
        saveSettings(updated)
    }

    override fun reloadSettings() {
        _settingsFlow.value = loadSettings()
        stateChanges.publish(DeclarativeStateKey.settings, DeclarativeStateKey.quickTextActions)
        log.info("Settings reloaded from file")
    }

    override val settings: Settings
        get() = _settingsFlow.value

    fun getLogsDir(): File {
        return File(gromozekaHome, "logs").apply { mkdirs() }
    }

    fun getCacheDir(): File {
        return File(gromozekaHome, "cache").apply { mkdirs() }
    }

    fun getSessionsDir(): File {
        return File(gromozekaHome, "sessions").apply { mkdirs() }
    }

    fun getLogsDirectory(): Path = Path(logPath)

    private fun validateSettings(settings: Settings) {
        val shortcutErrors = KeyboardShortcutValidator.validate(settings.userProfile.keyboardShortcuts)
            .filter { it.severity == KeyboardShortcutValidationSeverity.ERROR }
        require(shortcutErrors.isEmpty()) { shortcutErrors.joinToString { it.message } }
        validateLanguageCode(settings.userProfile.speechSettings.speechToText.mainLanguageCode)
        validateTtsSpeed(settings.userProfile.speechSettings.textToSpeech.speed)
    }

    private fun validateLanguageCode(languageCode: String) {
        require(languageCode.isNotBlank()) {
            "STT language code cannot be blank"
        }

        val isValidIso6391 = try {
            val locale = Locale.forLanguageTag(languageCode)
            locale.language.isNotBlank() && locale.language != "und"
        } catch (e: Exception) {
            false
        }

        val isValidLength = languageCode.length in 2..3
        val isAlphabetic = languageCode.all { it.isLetter() }

        require(isValidIso6391 && isValidLength && isAlphabetic) {
            "Invalid STT language code: '$languageCode'. " +
                "Must be a valid ISO 639-1 (2-letter) or ISO 639-3 (3-letter) code. " +
                "Examples: 'en', 'ru', 'zh', 'es', 'fra', 'deu'"
        }
    }

    private fun validateTtsSpeed(speed: Float) {
        require(speed in 0.25f..4.0f) {
            "Invalid TTS speed: $speed. Must be between 0.25 (slowest) and 4.0 (fastest). Default: 1.0"
        }
    }

    companion object {
        private const val REMOVED_LIVE_VOICE_SHORTCUT_ACTION = "TOGGLE_LIVE_VOICE"

        internal fun parseRuntimeEnabledAiConnectionIds(configuredValue: String?): Set<AiConnection.Id> {
            if (configuredValue == null) return emptySet()
            require(configuredValue.isNotBlank()) {
                "$RUNTIME_ENABLED_AI_CONNECTION_IDS_PROPERTY must not be blank when configured"
            }
            val rawIds = configuredValue.split(',').map(String::trim)
            require(rawIds.none(String::isBlank)) {
                "$RUNTIME_ENABLED_AI_CONNECTION_IDS_PROPERTY must contain comma-separated connection ids"
            }
            require(rawIds.distinct().size == rawIds.size) {
                "$RUNTIME_ENABLED_AI_CONNECTION_IDS_PROPERTY must not contain duplicate connection ids"
            }
            return rawIds.mapTo(linkedSetOf(), AiConnection::Id)
        }

        private fun configuredRuntimeEnabledAiConnectionIds(): Set<AiConnection.Id> =
            parseRuntimeEnabledAiConnectionIds(
                System.getProperty(RUNTIME_ENABLED_AI_CONNECTION_IDS_PROPERTY)
                    ?: System.getenv(RUNTIME_ENABLED_AI_CONNECTION_IDS_ENV)
            )

        private const val RUNTIME_ENABLED_AI_CONNECTION_IDS_PROPERTY =
            "gromozeka.ai.runtime-enabled-connection-ids"
        private const val RUNTIME_ENABLED_AI_CONNECTION_IDS_ENV =
            "GROMOZEKA_AI_RUNTIME_ENABLED_CONNECTION_IDS"
    }
}
