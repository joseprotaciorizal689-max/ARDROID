package com.example.ardroid.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.ardroidPrefs: DataStore<Preferences> by preferencesDataStore(name = "ardroid_settings")

data class IdeSettings(
    val darkTheme: Boolean = true,
    val editorFontSizeSp: Int = 14,
    val tabSize: Int = 4,
    val showLineNumbers: Boolean = true,
    val autoSave: Boolean = true,
    val autoIndent: Boolean = true,
    val serialBaudRate: Int = 115200,
    val serialFontSizeSp: Int = 13,
    val serialShowTimestamps: Boolean = true,
    val serialAutoScroll: Boolean = true,
    val serialSendNewline: Boolean = true,
    val lastProjectId: String = "",
    val customToolchainDir: String = "",
    val verifiedToolchains: Map<String, String> = emptyMap(),
    val offlineSetupVersionCode: Int = 0,
    val offlineSetupCompletedAt: Long = 0L,
    val lastOfflineReportJson: String = "",
)

class SettingsRepository(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }

    private object Keys {
        val DARK_THEME = booleanPreferencesKey("dark_theme")
        val EDITOR_FONT_SIZE = intPreferencesKey("editor_font_size")
        val TAB_SIZE = intPreferencesKey("tab_size")
        val LINE_NUMBERS = booleanPreferencesKey("show_line_numbers")
        val AUTO_SAVE = booleanPreferencesKey("auto_save")
        val AUTO_INDENT = booleanPreferencesKey("auto_indent")
        val SERIAL_BAUD = intPreferencesKey("serial_baud")
        val SERIAL_FONT_SIZE = intPreferencesKey("serial_font_size")
        val SERIAL_TIMESTAMPS = booleanPreferencesKey("serial_timestamps")
        val SERIAL_AUTO_SCROLL = booleanPreferencesKey("serial_auto_scroll")
        val SERIAL_NEWLINE = booleanPreferencesKey("serial_newline")
        val LAST_PROJECT_ID = stringPreferencesKey("last_project_id")
        val CUSTOM_TOOLCHAIN_DIR = stringPreferencesKey("custom_toolchain_dir")
        val VERIFIED_TOOLCHAINS_JSON = stringPreferencesKey("verified_toolchains_json")
        val OFFLINE_SETUP_VERSION_CODE = intPreferencesKey("offline_setup_version_code")
        val OFFLINE_SETUP_COMPLETED_AT = longPreferencesKey("offline_setup_completed_at")
        val LAST_OFFLINE_REPORT_JSON = stringPreferencesKey("last_offline_report_json")
    }

    val settingsFlow: Flow<IdeSettings> = context.ardroidPrefs.data.map { prefs ->
        val verifiedMap = prefs[Keys.VERIFIED_TOOLCHAINS_JSON]?.let { raw ->
            runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
        }.orEmpty()
        IdeSettings(
            darkTheme = prefs[Keys.DARK_THEME] ?: true,
            editorFontSizeSp = prefs[Keys.EDITOR_FONT_SIZE] ?: 14,
            tabSize = prefs[Keys.TAB_SIZE] ?: 4,
            showLineNumbers = prefs[Keys.LINE_NUMBERS] ?: true,
            autoSave = prefs[Keys.AUTO_SAVE] ?: true,
            autoIndent = prefs[Keys.AUTO_INDENT] ?: true,
            serialBaudRate = prefs[Keys.SERIAL_BAUD] ?: 115200,
            serialFontSizeSp = prefs[Keys.SERIAL_FONT_SIZE] ?: 13,
            serialShowTimestamps = prefs[Keys.SERIAL_TIMESTAMPS] ?: true,
            serialAutoScroll = prefs[Keys.SERIAL_AUTO_SCROLL] ?: true,
            serialSendNewline = prefs[Keys.SERIAL_NEWLINE] ?: true,
            lastProjectId = prefs[Keys.LAST_PROJECT_ID] ?: "",
            customToolchainDir = prefs[Keys.CUSTOM_TOOLCHAIN_DIR] ?: "",
            verifiedToolchains = verifiedMap,
            offlineSetupVersionCode = prefs[Keys.OFFLINE_SETUP_VERSION_CODE] ?: 0,
            offlineSetupCompletedAt = prefs[Keys.OFFLINE_SETUP_COMPLETED_AT] ?: 0L,
            lastOfflineReportJson = prefs[Keys.LAST_OFFLINE_REPORT_JSON] ?: "",
        )
    }

    suspend fun setDarkTheme(enabled: Boolean) {
        context.ardroidPrefs.edit { it[Keys.DARK_THEME] = enabled }
    }

    suspend fun setEditorFontSize(sizeSp: Int) {
        context.ardroidPrefs.edit { it[Keys.EDITOR_FONT_SIZE] = sizeSp.coerceIn(10, 26) }
    }

    suspend fun setTabSize(size: Int) {
        context.ardroidPrefs.edit { it[Keys.TAB_SIZE] = size.coerceIn(2, 8) }
    }

    suspend fun setShowLineNumbers(show: Boolean) {
        context.ardroidPrefs.edit { it[Keys.LINE_NUMBERS] = show }
    }

    suspend fun setAutoSave(enabled: Boolean) {
        context.ardroidPrefs.edit { it[Keys.AUTO_SAVE] = enabled }
    }

    suspend fun setAutoIndent(enabled: Boolean) {
        context.ardroidPrefs.edit { it[Keys.AUTO_INDENT] = enabled }
    }

    suspend fun setSerialBaudRate(baud: Int) {
        context.ardroidPrefs.edit { it[Keys.SERIAL_BAUD] = baud }
    }

    suspend fun setSerialFontSize(sizeSp: Int) {
        context.ardroidPrefs.edit { it[Keys.SERIAL_FONT_SIZE] = sizeSp.coerceIn(10, 24) }
    }

    suspend fun setSerialShowTimestamps(show: Boolean) {
        context.ardroidPrefs.edit { it[Keys.SERIAL_TIMESTAMPS] = show }
    }

    suspend fun setSerialAutoScroll(autoScroll: Boolean) {
        context.ardroidPrefs.edit { it[Keys.SERIAL_AUTO_SCROLL] = autoScroll }
    }

    suspend fun setSerialSendNewline(newline: Boolean) {
        context.ardroidPrefs.edit { it[Keys.SERIAL_NEWLINE] = newline }
    }

    suspend fun setLastProjectId(projectId: String) {
        context.ardroidPrefs.edit { it[Keys.LAST_PROJECT_ID] = projectId }
    }

    suspend fun setCustomToolchainDir(path: String) {
        context.ardroidPrefs.edit { it[Keys.CUSTOM_TOOLCHAIN_DIR] = path.trim() }
    }

    suspend fun recordVerifiedToolchainCompilation(toolchainId: String, summary: String) {
        context.ardroidPrefs.edit { prefs ->
            val current = prefs[Keys.VERIFIED_TOOLCHAINS_JSON]?.let { raw ->
                runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
            }.orEmpty().toMutableMap()
            current[toolchainId] = summary
            prefs[Keys.VERIFIED_TOOLCHAINS_JSON] = json.encodeToString(current)
        }
    }

    suspend fun clearVerifiedToolchainCompilation(toolchainId: String) {
        context.ardroidPrefs.edit { prefs ->
            val current = prefs[Keys.VERIFIED_TOOLCHAINS_JSON]?.let { raw ->
                runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
            }.orEmpty().toMutableMap()
            if (current.remove(toolchainId) != null) {
                prefs[Keys.VERIFIED_TOOLCHAINS_JSON] = json.encodeToString(current)
            }
        }
    }

    suspend fun recordOfflineSetupState(versionCode: Int, completedAtMs: Long, reportJson: String) {
        context.ardroidPrefs.edit { prefs ->
            prefs[Keys.OFFLINE_SETUP_VERSION_CODE] = versionCode
            prefs[Keys.OFFLINE_SETUP_COMPLETED_AT] = completedAtMs
            prefs[Keys.LAST_OFFLINE_REPORT_JSON] = reportJson
        }
    }

    suspend fun clearOfflineSetupState() {
        context.ardroidPrefs.edit { prefs ->
            prefs.remove(Keys.OFFLINE_SETUP_VERSION_CODE)
            prefs.remove(Keys.OFFLINE_SETUP_COMPLETED_AT)
            prefs.remove(Keys.LAST_OFFLINE_REPORT_JSON)
        }
    }
}
