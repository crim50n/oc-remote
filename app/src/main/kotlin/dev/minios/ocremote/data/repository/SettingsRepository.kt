package dev.minios.ocremote.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.minios.ocremote.data.sync.SyncSettings
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.FavoriteSessionSnapshot
import dev.minios.ocremote.domain.model.SessionCategory
import dev.minios.ocremote.domain.model.SessionReadMarker
import dev.minios.ocremote.domain.model.WebOpeningPreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

internal fun remapServerScopedKey(key: String, serverIdMapping: Map<String, String>): String? {
    val separator = key.indexOf(':')
    if (separator <= 0 || separator == key.lastIndex) return null
    val localServerId = serverIdMapping[key.substring(0, separator)] ?: return null
    return "$localServerId:${key.substring(separator + 1)}"
}

/**
 * App-wide settings stored in DataStore.
 */
@Singleton
class SettingsRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    private val json: Json,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context
) {
    companion object {
        const val DEFAULT_DYNAMIC_COLOR = false
        internal val ADDITIONAL_API_FEATURES_KEY = booleanPreferencesKey("additional_api_features")
        internal val WEB_OPENING_PREFERENCE_KEY = stringPreferencesKey("web_opening_preference")
        internal val ACCENT_COLOR_KEY = stringPreferencesKey("app_accent_color")
        internal val PALETTE_KEY = stringPreferencesKey("app_palette")
        internal val CUSTOM_THEME_KEY = stringPreferencesKey("custom_theme")

        internal fun additionalApiFeaturesEnabled(preferences: Preferences): Boolean =
            preferences[ADDITIONAL_API_FEATURES_KEY] ?: false

        private val LANGUAGE_KEY = stringPreferencesKey("app_language")
        private val THEME_KEY = stringPreferencesKey("app_theme")
        private val DYNAMIC_COLOR_KEY = booleanPreferencesKey("dynamic_color")
        private val FONT_SIZE_KEY = stringPreferencesKey("chat_font_size")
        private val NOTIFICATIONS_KEY = booleanPreferencesKey("notifications_enabled")

        private val INITIAL_MESSAGE_COUNT_KEY = intPreferencesKey("initial_message_count")
        private val MESSAGE_HISTORY_RESPONSE_LIMIT_MB_KEY = intPreferencesKey("message_history_response_limit_mb")
        private val RECENT_DIRECTORY_COUNT_KEY = intPreferencesKey("recent_directory_count")
        private val CODE_WORD_WRAP_KEY = booleanPreferencesKey("code_word_wrap")
        private val CONFIRM_BEFORE_SEND_KEY = booleanPreferencesKey("confirm_before_send")
        private val DICTATION_TOGGLE_MODE_KEY = booleanPreferencesKey("dictation_toggle_mode")
        private val AMOLED_DARK_KEY = booleanPreferencesKey("amoled_dark")
        private val COMPACT_MESSAGES_KEY = booleanPreferencesKey("compact_messages")
        private val COLLAPSE_TOOLS_KEY = booleanPreferencesKey("collapse_tools")
        private val HIDE_TOOL_DETAILS_KEY = booleanPreferencesKey("hide_tool_details")
        private val EXPAND_REASONING_KEY = booleanPreferencesKey("expand_reasoning")
        private val SHOW_TURN_DIVIDERS_KEY = booleanPreferencesKey("show_turn_dividers")
        private val SHOW_VOICE_BACKEND_ANSWERS_KEY = booleanPreferencesKey("show_voice_backend_answers")
        private val GROUP_SESSIONS_BY_PROJECT_KEY = booleanPreferencesKey("group_sessions_by_project")
        private val SESSION_SORT_KEY = stringPreferencesKey("session_list_sort")
        private val FAVORITES_ENABLED_KEY = booleanPreferencesKey("favorites_enabled")
        private val CATEGORIES_ENABLED_KEY = booleanPreferencesKey("categories_enabled")
        private val TABS_ENABLED_KEY = booleanPreferencesKey("tabs_enabled")
        private val DESKTOP_FULL_WIDTH_KEY = booleanPreferencesKey("desktop_full_width_chat")
        private val HAPTIC_FEEDBACK_KEY = booleanPreferencesKey("haptic_feedback")
        private val HAPTIC_STRENGTH_KEY = stringPreferencesKey("haptic_strength")
        private val HAPTIC_DURATION_KEY = intPreferencesKey("haptic_duration_ms")
        private val HAPTIC_AMPLITUDE_KEY = intPreferencesKey("haptic_amplitude")
        private val RECONNECT_MODE_KEY = stringPreferencesKey("reconnect_mode")
        private val BACKGROUND_WAKE_LOCK_KEY = booleanPreferencesKey("background_wake_lock")
        private val KEEP_SCREEN_ON_KEY = booleanPreferencesKey("keep_screen_on")
        private val READING_AUTO_HIDE_KEY = booleanPreferencesKey("reading_auto_hide")
        private val READING_HIDE_STATUS_KEY = booleanPreferencesKey("reading_hide_status")
        private val READING_HIDE_NAVIGATION_KEY = booleanPreferencesKey("reading_hide_navigation")
        private val SILENT_NOTIFICATIONS_KEY = booleanPreferencesKey("silent_notifications")
        private val DELIVERY_KEY = stringPreferencesKey("background_delivery")
        private val COMPRESS_IMAGE_ATTACHMENTS_KEY = booleanPreferencesKey("compress_image_attachments")
        private val IMAGE_ATTACHMENT_MAX_LONG_SIDE_KEY = intPreferencesKey("image_attachment_max_long_side")
        private val IMAGE_ATTACHMENT_WEBP_QUALITY_KEY = intPreferencesKey("image_attachment_webp_quality")
        private val SHOW_LOCAL_RUNTIME_KEY = booleanPreferencesKey("show_local_runtime")
        private val TERMINAL_FONT_SIZE_KEY = floatPreferencesKey("terminal_font_size")
        private val SHOW_TERMINAL_PANEL_HINT_KEY = booleanPreferencesKey("show_terminal_panel_hint")
        private val LOCAL_SETUP_COMPLETED_KEY = booleanPreferencesKey("local_setup_completed")
        internal val LOCAL_SERVER_CHANNEL_KEY = stringPreferencesKey("local_server_channel")
        private val LOCAL_PROXY_ENABLED_KEY = booleanPreferencesKey("local_proxy_enabled")
        private val LOCAL_PROXY_URL_KEY = stringPreferencesKey("local_proxy_url")
        private val LOCAL_PROXY_NO_PROXY_KEY = stringPreferencesKey("local_proxy_no_proxy")
        private val LOCAL_SERVER_ALLOW_LAN_KEY = booleanPreferencesKey("local_server_allow_lan")
        private val LOCAL_SERVER_USERNAME_KEY = stringPreferencesKey("local_server_username")
        private val LOCAL_SERVER_PASSWORD_KEY = stringPreferencesKey("local_server_password")
        private val LOCAL_SERVER_RUN_IN_BACKGROUND_KEY = booleanPreferencesKey("local_server_run_in_background")
        private val LOCAL_SERVER_AUTO_START_KEY = booleanPreferencesKey("local_server_auto_start")
        private val LOCAL_SERVER_STARTUP_TIMEOUT_SEC_KEY = intPreferencesKey("local_server_startup_timeout_sec")
        private val SESSION_CATEGORIES_KEY = stringPreferencesKey("session_categories")
        private val CROSS_SERVER_FAVORITE_ORDER_KEY = stringPreferencesKey("cross_server_favorite_order")
        private val FAVORITE_SESSION_SNAPSHOTS_KEY = stringPreferencesKey("favorite_session_snapshots")

        /** SharedPreferences name used for synchronous locale reads in attachBaseContext. */
        private const val LOCALE_PREFS = "locale_prefs"
        private const val LOCALE_PREFS_KEY = "app_language"

        private const val SERVER_MODEL_HIDDEN_PREFIX = "server_model_hidden_"
        private const val SERVER_PINNED_SESSIONS_PREFIX = "server_pinned_sessions_"
        private const val SERVER_FAVORITE_SESSIONS_PREFIX = "server_favorite_sessions_"
        private const val SERVER_SESSION_CATEGORY_PREFIX = "server_session_category_"
        private const val SERVER_SESSION_READ_PREFIX = "server_session_read_"

        internal fun dynamicColorEnabled(preferences: Preferences): Boolean =
            preferences[DYNAMIC_COLOR_KEY] ?: DEFAULT_DYNAMIC_COLOR

        private fun hapticPatternForStrength(strength: String): Pair<Int, Int> = when (strength) {
            "light" -> 18 to 80
            "strong" -> 48 to 255
            else -> 30 to 160
        }

        /** Read stored language synchronously — safe to call before Hilt init. */
        fun getStoredLanguage(context: Context): String {
            return context.getSharedPreferences(LOCALE_PREFS, Context.MODE_PRIVATE)
                .getString(LOCALE_PREFS_KEY, "") ?: ""
        }
    }

    private fun serverModelHiddenKey(serverId: String) =
        stringSetPreferencesKey(SERVER_MODEL_HIDDEN_PREFIX + serverId)

    private fun serverPinnedSessionsKey(serverId: String) =
        stringPreferencesKey(SERVER_PINNED_SESSIONS_PREFIX + serverId)

    private fun serverFavoriteSessionsKey(serverId: String) =
        stringPreferencesKey(SERVER_FAVORITE_SESSIONS_PREFIX + serverId)

    private fun serverSessionCategoryKey(serverId: String) =
        stringPreferencesKey(SERVER_SESSION_CATEGORY_PREFIX + serverId)

    private fun serverSessionReadKey(serverId: String) =
        stringPreferencesKey(SERVER_SESSION_READ_PREFIX + serverId)

    /** Missing markers mean unknown, not unread. They remain local to this device. */
    fun sessionReadMarkers(serverId: String): Flow<Map<String, SessionReadMarker>> =
        dataStore.data.map { preferences ->
            preferences[serverSessionReadKey(serverId)]?.let { encoded ->
                runCatching { json.decodeFromString<Map<String, SessionReadMarker>>(encoded) }
                    .getOrDefault(emptyMap())
            }.orEmpty()
        }

    /** Advance only to the visible, loaded server snapshot; stale UI collectors cannot go backwards. */
    suspend fun markSessionRead(serverId: String, sessionId: String, createdAt: Long, updatedAt: Long) {
        require(serverId.isNotBlank() && serverId.length <= 256 && serverId.none(Char::isISOControl))
        require(sessionId.startsWith("ses_") && sessionId.length <= 256 && sessionId.none(Char::isISOControl))
        if (createdAt < 0 || updatedAt < createdAt) return
        dataStore.edit { preferences ->
            val key = serverSessionReadKey(serverId)
            val stored = preferences[key]?.let { encoded ->
                runCatching { json.decodeFromString<Map<String, SessionReadMarker>>(encoded) }
                    .getOrDefault(emptyMap())
            }.orEmpty()
            val previous = stored[sessionId]
            if (previous?.createdAt == createdAt && previous.readThroughUpdatedAt >= updatedAt) return@edit
            preferences[key] = json.encodeToString(stored + (sessionId to SessionReadMarker(createdAt, updatedAt)))
        }
    }

    val sessionCategories: Flow<List<SessionCategory>> = dataStore.data.map { preferences ->
        preferences[SESSION_CATEGORIES_KEY]?.let { encoded ->
            runCatching { json.decodeFromString<List<SessionCategory>>(encoded) }.getOrDefault(emptyList())
        }.orEmpty()
    }

    val crossServerFavoriteOrder: Flow<List<String>> = dataStore.data.map { preferences ->
        preferences[CROSS_SERVER_FAVORITE_ORDER_KEY]
            ?.lineSequence()
            ?.filter(String::isNotBlank)
            ?.distinct()
            ?.toList()
            .orEmpty()
    }

    val favoriteSessionSnapshots: Flow<Map<String, FavoriteSessionSnapshot>> = dataStore.data.map { preferences ->
        preferences[FAVORITE_SESSION_SNAPSHOTS_KEY]?.let { encoded ->
            runCatching { json.decodeFromString<Map<String, FavoriteSessionSnapshot>>(encoded) }.getOrDefault(emptyMap())
        }.orEmpty()
    }

    fun sessionCategoryAssignments(serverId: String): Flow<Map<String, String>> = dataStore.data.map { preferences ->
        preferences[serverSessionCategoryKey(serverId)]?.let { encoded ->
            runCatching { json.decodeFromString<Map<String, String>>(encoded) }.getOrDefault(emptyMap())
        }.orEmpty()
    }

    suspend fun saveSessionCategory(category: SessionCategory) {
        dataStore.edit { preferences ->
            val categories = preferences[SESSION_CATEGORIES_KEY]?.let { encoded ->
                runCatching { json.decodeFromString<List<SessionCategory>>(encoded) }.getOrDefault(emptyList())
            }.orEmpty().toMutableList()
            val index = categories.indexOfFirst { it.id == category.id }
            if (index >= 0) categories[index] = category else categories += category
            preferences[SESSION_CATEGORIES_KEY] = json.encodeToString(categories)
        }
    }

    suspend fun deleteSessionCategory(categoryId: String) {
        dataStore.edit { preferences ->
            val categories = preferences[SESSION_CATEGORIES_KEY]?.let { encoded ->
                runCatching { json.decodeFromString<List<SessionCategory>>(encoded) }.getOrDefault(emptyList())
            }.orEmpty().filterNot { it.id == categoryId }
            preferences[SESSION_CATEGORIES_KEY] = json.encodeToString(categories)
        }
    }

    suspend fun setSessionCategory(serverId: String, sessionId: String, categoryId: String?) {
        dataStore.edit { preferences ->
            val key = serverSessionCategoryKey(serverId)
            val assignments = preferences[key]?.let { encoded ->
                runCatching { json.decodeFromString<Map<String, String>>(encoded) }.getOrDefault(emptyMap())
            }.orEmpty().toMutableMap()
            if (categoryId == null) assignments.remove(sessionId) else assignments[sessionId] = categoryId
            preferences[key] = json.encodeToString(assignments)
        }
    }

    fun favoriteSessionIds(serverId: String): Flow<List<String>> = dataStore.data.map { preferences ->
        (preferences[serverFavoriteSessionsKey(serverId)] ?: preferences[serverPinnedSessionsKey(serverId)])
            ?.lineSequence()
            ?.filter(String::isNotBlank)
            ?.distinct()
            ?.toList()
            .orEmpty()
    }

    suspend fun setSessionFavorite(
        serverId: String,
        sessionId: String,
        favorite: Boolean,
        snapshot: FavoriteSessionSnapshot? = null,
    ) {
        dataStore.edit { preferences ->
            val key = serverFavoriteSessionsKey(serverId)
            val legacyKey = serverPinnedSessionsKey(serverId)
            val current = (preferences[key] ?: preferences[legacyKey])
                ?.lineSequence()
                ?.filter(String::isNotBlank)
                ?.distinct()
                ?.toList()
                .orEmpty()
            val updated = if (favorite) {
                listOf(sessionId) + current.filterNot { it == sessionId }
            } else {
                current.filterNot { it == sessionId }
            }
            preferences[key] = updated.joinToString("\n")
            preferences.remove(legacyKey)
            val snapshotKey = favoriteSessionSnapshotKey(serverId, sessionId)
            val snapshots = preferences[FAVORITE_SESSION_SNAPSHOTS_KEY]?.let { encoded ->
                runCatching {
                    json.decodeFromString<Map<String, FavoriteSessionSnapshot>>(encoded)
                }.getOrDefault(emptyMap())
            }.orEmpty().toMutableMap()
            if (!favorite) snapshots.remove(snapshotKey) else if (snapshot != null) snapshots[snapshotKey] = snapshot
            preferences[FAVORITE_SESSION_SNAPSHOTS_KEY] = json.encodeToString(snapshots)
        }
    }

    suspend fun cacheFavoriteSessionSnapshots(snapshots: Map<String, FavoriteSessionSnapshot>) {
        if (snapshots.isEmpty()) return
        dataStore.edit { preferences ->
            val current = preferences[FAVORITE_SESSION_SNAPSHOTS_KEY]?.let { encoded ->
                runCatching {
                    json.decodeFromString<Map<String, FavoriteSessionSnapshot>>(encoded)
                }.getOrDefault(emptyMap())
            }.orEmpty()
            val updated = current + snapshots
            if (updated != current) {
                preferences[FAVORITE_SESSION_SNAPSHOTS_KEY] = json.encodeToString(updated)
            }
        }
    }

    fun favoriteSessionSnapshotKey(serverId: String, sessionId: String): String = "$serverId:$sessionId"

    suspend fun moveFavoriteSession(serverId: String, sessionId: String, offset: Int) {
        if (offset == 0) return
        dataStore.edit { preferences ->
            val key = serverFavoriteSessionsKey(serverId)
            val legacyKey = serverPinnedSessionsKey(serverId)
            val current = (preferences[key] ?: preferences[legacyKey])
                ?.lineSequence()
                ?.filter(String::isNotBlank)
                ?.distinct()
                ?.toMutableList()
                ?: mutableListOf()
            val from = current.indexOf(sessionId)
            if (from < 0) return@edit
            val to = (from + offset).coerceIn(0, current.lastIndex)
            if (from == to) return@edit
            current[from] = current[to]
            current[to] = sessionId
            preferences[key] = current.joinToString("\n")
            preferences.remove(legacyKey)
        }
    }

    suspend fun setCrossServerFavoriteOrderItem(itemKey: String, favorite: Boolean) {
        dataStore.edit { preferences ->
            val current = preferences[CROSS_SERVER_FAVORITE_ORDER_KEY]
                ?.lineSequence()
                ?.filter(String::isNotBlank)
                ?.distinct()
                ?.toList()
                .orEmpty()
            val updated = if (favorite) {
                if (itemKey in current) current else current + itemKey
            } else {
                current.filterNot { it == itemKey }
            }
            preferences[CROSS_SERVER_FAVORITE_ORDER_KEY] = updated.joinToString("\n")
        }
    }

    suspend fun setCrossServerFavoriteOrder(itemKeys: List<String>) {
        dataStore.edit { preferences ->
            preferences[CROSS_SERVER_FAVORITE_ORDER_KEY] = itemKeys.distinct().joinToString("\n")
        }
    }

    // Missing key deliberately stays false on both fresh and existing installations. Local to this
    // installation: importing older sync settings must not opt a user into additional workflows.
    val additionalApiFeatures: Flow<Boolean> = dataStore.data.map(::additionalApiFeaturesEnabled)

    suspend fun setAdditionalApiFeatures(enabled: Boolean) {
        dataStore.edit { it[ADDITIONAL_API_FEATURES_KEY] = enabled }
    }

    /** Selected language code (e.g. "en", "ru", "de") or empty string for system default. */
    val appLanguage: Flow<String> = dataStore.data.map { preferences ->
        preferences[LANGUAGE_KEY] ?: ""
    }

    /**
     * Selected theme: "system", "light", or "dark".
     */
    val appTheme: Flow<String> = dataStore.data.map { preferences ->
        preferences[THEME_KEY] ?: "system"
    }

    /** Palette, accent, and any active custom colors are intentionally excluded from settings sync. */
    val interfaceColors: Flow<InterfaceColors> = dataStore.data.map { preferences ->
        val palette = preferences[PALETTE_KEY]
        Triple(palette, preferences[ACCENT_COLOR_KEY], preferences[CUSTOM_THEME_KEY].takeIf { palette == AppPalette.CUSTOM.id })
    }.distinctUntilChanged().map { (palette, accent, custom) ->
        InterfaceColors.fromStoredIds(palette, accent, CustomTheme.fromStoredValue(custom))
    }

    /** Retain the builder's last saved colors even when another palette is selected. */
    val savedCustomTheme: Flow<CustomTheme?> = dataStore.data.map { it[CUSTOM_THEME_KEY] }
        .distinctUntilChanged().map { CustomTheme.fromStoredValue(it) }

    suspend fun saveCustomTheme(theme: CustomTheme, replaceWallpaper: Boolean = false) {
        dataStore.edit { preferences ->
            preferences[CUSTOM_THEME_KEY] = theme.toStoredValue()
            preferences[PALETTE_KEY] = AppPalette.CUSTOM.id
            preferences[ACCENT_COLOR_KEY] = AppAccentColor.DEFAULT.id
            if (replaceWallpaper && dynamicColorEnabled(preferences)) preferences[DYNAMIC_COLOR_KEY] = false
        }
    }

    suspend fun setAccentColor(accentColor: AppAccentColor) {
        setInterfaceColors(AppPalette.CLASSIC, accentColor)
    }

    suspend fun setPalette(palette: AppPalette) {
        setInterfaceColors(palette, AppAccentColor.DEFAULT)
    }

    /** A palette and any Classic accent are stored together. */
    suspend fun setInterfaceColors(palette: AppPalette, accentColor: AppAccentColor) {
        dataStore.edit { preferences ->
            if (palette == AppPalette.CUSTOM) {
                checkNotNull(CustomTheme.fromStoredValue(preferences[CUSTOM_THEME_KEY]))
            }
            preferences[PALETTE_KEY] = palette.id
            preferences[ACCENT_COLOR_KEY] =
                if (palette.supportsStandaloneAccent) accentColor.id else AppAccentColor.DEFAULT.id
        }
    }

    /** Local, app-global choice; old installs do not inherit a browser default. */
    val webOpeningPreference: Flow<WebOpeningPreference> = dataStore.data.map { preferences ->
        WebOpeningPreference.fromStoredValue(preferences[WEB_OPENING_PREFERENCE_KEY])
    }

    suspend fun setWebOpeningPreference(preference: WebOpeningPreference) {
        dataStore.edit { it[WEB_OPENING_PREFERENCE_KEY] = preference.name }
    }

    /**
     * Set the app language. Pass empty string to use system default.
     * Also writes to SharedPreferences for synchronous read in attachBaseContext.
     */
    suspend fun setAppLanguage(languageCode: String) {
        context.getSharedPreferences(LOCALE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(LOCALE_PREFS_KEY, languageCode)
            .apply()
        dataStore.edit { preferences ->
            preferences[LANGUAGE_KEY] = languageCode
        }
    }

    /**
     * Set the app theme. Valid values: "system", "light", "dark".
     */
    suspend fun setAppTheme(theme: String) {
        dataStore.edit { preferences ->
            preferences[THEME_KEY] = theme
        }
    }

    /**
     * Whether dynamic colors (Material You) are enabled. Default: false.
     */
    val dynamicColor: Flow<Boolean> = dataStore.data.map { preferences ->
        dynamicColorEnabled(preferences)
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[DYNAMIC_COLOR_KEY] = enabled
        }
    }

    /**
     * Chat font size: "small", "medium", "large". Default: "medium".
     */
    val chatFontSize: Flow<String> = dataStore.data.map { preferences ->
        preferences[FONT_SIZE_KEY] ?: "medium"
    }

    suspend fun setChatFontSize(size: String) {
        dataStore.edit { preferences ->
            preferences[FONT_SIZE_KEY] = size
        }
    }

    /**
     * Whether task completion notifications are enabled. Default: true.
     */
    val notificationsEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[NOTIFICATIONS_KEY] ?: true
    }

    suspend fun setNotificationsEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[NOTIFICATIONS_KEY] = enabled
        }
    }

    // Transport support depends on this installation, not the synced account.
    val backgroundDelivery = dataStore.data.map { preferences ->
        BackgroundDelivery.entries.firstOrNull { it.name == preferences[DELIVERY_KEY] } ?: BackgroundDelivery.AUTO
    }

    suspend fun setBackgroundDelivery(mode: BackgroundDelivery) {
        dataStore.edit { it[DELIVERY_KEY] = mode.name }
    }

    /**
     * Initial number of messages to load per session. Default: 50.
     */
    val initialMessageCount: Flow<Int> = dataStore.data.map { preferences ->
        preferences[INITIAL_MESSAGE_COUNT_KEY] ?: 50
    }

    suspend fun setInitialMessageCount(count: Int) {
        dataStore.edit { preferences ->
            preferences[INITIAL_MESSAGE_COUNT_KEY] = count
        }
    }

    /** Maximum uncompressed message-history response size before adaptive fallback. Default: 24 MB. */
    val messageHistoryResponseLimitMb: Flow<Int> = dataStore.data.map { preferences ->
        (preferences[MESSAGE_HISTORY_RESPONSE_LIMIT_MB_KEY] ?: 24).coerceIn(8, 128)
    }

    suspend fun setMessageHistoryResponseLimitMb(limitMb: Int) {
        dataStore.edit { preferences ->
            preferences[MESSAGE_HISTORY_RESPONSE_LIMIT_MB_KEY] = limitMb.coerceIn(8, 128)
        }
    }

    /** Number of directories shown in the quick new-session dialog. Default: 20. */
    val recentDirectoryCount: Flow<Int> = dataStore.data.map { preferences ->
        (preferences[RECENT_DIRECTORY_COUNT_KEY] ?: 20).coerceIn(5, 50)
    }

    suspend fun setRecentDirectoryCount(count: Int) {
        dataStore.edit { preferences ->
            preferences[RECENT_DIRECTORY_COUNT_KEY] = count.coerceIn(5, 50)
        }
    }

    /**
     * Whether code blocks use word wrap (true) or horizontal scroll (false). Default: false.
     */
    val codeWordWrap: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[CODE_WORD_WRAP_KEY] ?: false
    }

    suspend fun setCodeWordWrap(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[CODE_WORD_WRAP_KEY] = enabled
        }
    }

    /**
     * Whether to show confirmation dialog before sending a message. Default: false.
     */
    val confirmBeforeSend: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[CONFIRM_BEFORE_SEND_KEY] ?: false
    }

    suspend fun setConfirmBeforeSend(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[CONFIRM_BEFORE_SEND_KEY] = enabled
        }
    }

    /** Local input preference. Missing keys preserve hold-to-dictate on existing installations. */
    val dictationToggleMode: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[DICTATION_TOGGLE_MODE_KEY] ?: false
    }

    suspend fun setDictationToggleMode(enabled: Boolean) {
        dataStore.edit { it[DICTATION_TOGGLE_MODE_KEY] = enabled }
    }

    /**
     * Whether AMOLED pure black dark theme is enabled. Default: false.
     */
    val amoledDark: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[AMOLED_DARK_KEY] ?: false
    }

    suspend fun setAmoledDark(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[AMOLED_DARK_KEY] = enabled
        }
    }

    /**
     * Whether compact message spacing is enabled. Default: false.
     */
    val compactMessages: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[COMPACT_MESSAGES_KEY] ?: false
    }

    suspend fun setCompactMessages(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[COMPACT_MESSAGES_KEY] = enabled
        }
    }

    /**
     * Whether tool cards are collapsed by default. Default: false.
     */
    val collapseTools: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[COLLAPSE_TOOLS_KEY] ?: false
    }

    suspend fun setCollapseTools(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[COLLAPSE_TOOLS_KEY] = enabled
        }
    }

    /** Whether tool cards omit their expandable details to reduce rendering memory. Default: false. */
    val hideToolDetails: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[HIDE_TOOL_DETAILS_KEY] ?: false
    }

    suspend fun setHideToolDetails(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[HIDE_TOOL_DETAILS_KEY] = enabled
        }
    }

    val expandReasoning: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[EXPAND_REASONING_KEY] ?: false
    }

    suspend fun setExpandReasoning(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[EXPAND_REASONING_KEY] = enabled }
    }

    val showTurnDividers: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[SHOW_TURN_DIVIDERS_KEY] ?: true
    }

    suspend fun setShowTurnDividers(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[SHOW_TURN_DIVIDERS_KEY] = enabled }
    }

    /** Local display preference only; changing it does not alter voice routing or call lifetime. */
    val showVoiceBackendAnswers: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[SHOW_VOICE_BACKEND_ANSWERS_KEY] ?: false
    }

    suspend fun setShowVoiceBackendAnswers(enabled: Boolean) {
        dataStore.edit { it[SHOW_VOICE_BACKEND_ANSWERS_KEY] = enabled }
    }

    val sessionFeatures: Flow<dev.minios.ocremote.domain.model.SessionFeatures> = dataStore.data.map {
        dev.minios.ocremote.domain.model.SessionFeatures(
            favorites = it[FAVORITES_ENABLED_KEY] ?: true,
            categories = it[CATEGORIES_ENABLED_KEY] ?: true,
            tabs = it[TABS_ENABLED_KEY] ?: true,
        )
    }

    suspend fun setFavoritesEnabled(enabled: Boolean) { dataStore.edit { it[FAVORITES_ENABLED_KEY] = enabled } }
    suspend fun setCategoriesEnabled(enabled: Boolean) { dataStore.edit { it[CATEGORIES_ENABLED_KEY] = enabled } }
    suspend fun setTabsEnabled(enabled: Boolean) { dataStore.edit { it[TABS_ENABLED_KEY] = enabled } }
    val desktopFullWidthChat: Flow<Boolean> = dataStore.data.map { it[DESKTOP_FULL_WIDTH_KEY] ?: false }
    suspend fun setDesktopFullWidthChat(enabled: Boolean) { dataStore.edit { it[DESKTOP_FULL_WIDTH_KEY] = enabled } }

    val groupSessionsByProject: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[GROUP_SESSIONS_BY_PROJECT_KEY] ?: false
    }

    suspend fun setGroupSessionsByProject(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[GROUP_SESSIONS_BY_PROJECT_KEY] = enabled }
    }

    val sessionListSort: Flow<String?> = dataStore.data.map { it[SESSION_SORT_KEY] }

    suspend fun setSessionListSort(sort: String) {
        dataStore.edit { it[SESSION_SORT_KEY] = sort }
    }

    /**
     * Whether haptic feedback is enabled. Default: true.
     */
    val hapticFeedback: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[HAPTIC_FEEDBACK_KEY] ?: true
    }

    suspend fun setHapticFeedback(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[HAPTIC_FEEDBACK_KEY] = enabled
        }
    }

    val hapticStrength: Flow<String> = dataStore.data.map { preferences ->
        preferences[HAPTIC_STRENGTH_KEY]?.takeIf { it in setOf("light", "medium", "strong") } ?: "medium"
    }

    val hapticDurationMillis: Flow<Int> = dataStore.data.map { preferences ->
        val fallback = hapticPatternForStrength(preferences[HAPTIC_STRENGTH_KEY] ?: "medium")
        (preferences[HAPTIC_DURATION_KEY] ?: fallback.first).coerceIn(5, 100)
    }

    val hapticAmplitude: Flow<Int> = dataStore.data.map { preferences ->
        val fallback = hapticPatternForStrength(preferences[HAPTIC_STRENGTH_KEY] ?: "medium")
        (preferences[HAPTIC_AMPLITUDE_KEY] ?: fallback.second).coerceIn(1, 255)
    }

    suspend fun setHapticPattern(durationMillis: Int, amplitude: Int) {
        dataStore.edit { preferences ->
            preferences[HAPTIC_DURATION_KEY] = durationMillis.coerceIn(5, 100)
            preferences[HAPTIC_AMPLITUDE_KEY] = amplitude.coerceIn(1, 255)
        }
    }

    /**
     * Reconnect mode: "aggressive" (1-5s), "normal" (1-30s), "conservative" (1-60s).
     * Default: "normal".
     */
    val reconnectMode: Flow<String> = dataStore.data.map { preferences ->
        preferences[RECONNECT_MODE_KEY] ?: "normal"
    }

    suspend fun setReconnectMode(mode: String) {
        dataStore.edit { preferences ->
            preferences[RECONNECT_MODE_KEY] = mode
        }
    }

    /**
     * Whether background SSE connections keep the CPU awake. Default: false.
     */
    val backgroundWakeLock: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[BACKGROUND_WAKE_LOCK_KEY] ?: false
    }

    suspend fun setBackgroundWakeLock(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[BACKGROUND_WAKE_LOCK_KEY] = enabled
        }
    }

    /**
     * Whether to keep screen on during streaming. Default: false.
     */
    val keepScreenOn: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEEP_SCREEN_ON_KEY] ?: false
    }

    val readingAutoHide: Flow<Boolean> = dataStore.data.map { it[READING_AUTO_HIDE_KEY] ?: true }
    val workspaceGrid: Flow<Boolean> = dataStore.data.map { it[booleanPreferencesKey("workspace_grid")] ?: false }
    suspend fun setWorkspaceGrid(enabled: Boolean) { dataStore.edit { it[booleanPreferencesKey("workspace_grid")] = enabled } }
    val readingHideStatus: Flow<Boolean> = dataStore.data.map { it[READING_HIDE_STATUS_KEY] ?: true }
    val readingHideNavigation: Flow<Boolean> = dataStore.data.map { it[READING_HIDE_NAVIGATION_KEY] ?: false }

    suspend fun setReadingAutoHide(enabled: Boolean) { dataStore.edit { it[READING_AUTO_HIDE_KEY] = enabled } }
    suspend fun setReadingHideStatus(enabled: Boolean) { dataStore.edit { it[READING_HIDE_STATUS_KEY] = enabled } }
    suspend fun setReadingHideNavigation(enabled: Boolean) { dataStore.edit { it[READING_HIDE_NAVIGATION_KEY] = enabled } }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEEP_SCREEN_ON_KEY] = enabled
        }
    }

    /**
     * Whether notifications are silent (no sound/vibration). Default: false.
     */
    val silentNotifications: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[SILENT_NOTIFICATIONS_KEY] ?: false
    }

    suspend fun setSilentNotifications(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[SILENT_NOTIFICATIONS_KEY] = enabled
        }
    }

    /**
     * Whether image attachments are optimized (resize + WebP) before sending. Default: true.
     */
    val compressImageAttachments: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[COMPRESS_IMAGE_ATTACHMENTS_KEY] ?: true
    }

    suspend fun setCompressImageAttachments(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[COMPRESS_IMAGE_ATTACHMENTS_KEY] = enabled
        }
    }

    /**
     * Max long side (in px) used when resizing image attachments before sending.
     * Use 0 to keep original resolution. Default: 1440.
     */
    val imageAttachmentMaxLongSide: Flow<Int> = dataStore.data.map { preferences ->
        val value = preferences[IMAGE_ATTACHMENT_MAX_LONG_SIDE_KEY] ?: 1440
        if (value <= 0) 0 else value.coerceIn(720, 4096)
    }

    suspend fun setImageAttachmentMaxLongSide(px: Int) {
        dataStore.edit { preferences ->
            preferences[IMAGE_ATTACHMENT_MAX_LONG_SIDE_KEY] = if (px <= 0) 0 else px.coerceIn(720, 4096)
        }
    }

    /**
     * WebP quality used for image attachment optimization. Default: 60.
     */
    val imageAttachmentWebpQuality: Flow<Int> = dataStore.data.map { preferences ->
        (preferences[IMAGE_ATTACHMENT_WEBP_QUALITY_KEY] ?: 60).coerceIn(1, 100)
    }

    suspend fun setImageAttachmentWebpQuality(quality: Int) {
        dataStore.edit { preferences ->
            preferences[IMAGE_ATTACHMENT_WEBP_QUALITY_KEY] = quality.coerceIn(1, 100)
        }
    }

    /**
     * Whether to show local runtime controls on Home screen. Default: true.
     */
    val showLocalRuntime: Flow<Boolean> = dataStore.data.map { preferences ->
        dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME && (preferences[SHOW_LOCAL_RUNTIME_KEY] ?: true)
    }

    suspend fun setShowLocalRuntime(enabled: Boolean) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        dataStore.edit { preferences ->
            preferences[SHOW_LOCAL_RUNTIME_KEY] = enabled
        }
    }

    /**
     * Default terminal font size in sp. Default: 13.
     */
    val terminalFontSize: Flow<Float> = dataStore.data.map { preferences ->
        (preferences[TERMINAL_FONT_SIZE_KEY] ?: 13f).coerceIn(6f, 20f)
    }

    suspend fun setTerminalFontSize(size: Float) {
        dataStore.edit { preferences ->
            preferences[TERMINAL_FONT_SIZE_KEY] = size.coerceIn(6f, 20f)
        }
    }

    val showTerminalPanelHint: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[SHOW_TERMINAL_PANEL_HINT_KEY] ?: true
    }

    suspend fun setShowTerminalPanelHint(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[SHOW_TERMINAL_PANEL_HINT_KEY] = enabled
        }
    }

    /**
     * Whether the local Termux setup has been completed at least once.
     */
    val localServerChannel: Flow<dev.minios.ocremote.domain.model.LocalServerChannel> = dataStore.data.map {
        dev.minios.ocremote.domain.model.LocalServerChannel.fromPreference(it[LOCAL_SERVER_CHANNEL_KEY])
    }

    // One atomic preference emission avoids probing intermediate/default launch configurations.
    internal val localRuntimeLaunchConfiguration: Flow<LocalRuntimeLaunchConfiguration> = dataStore.data.map {
        LocalRuntimeLaunchConfiguration(
            channel = dev.minios.ocremote.domain.model.LocalServerChannel.fromPreference(it[LOCAL_SERVER_CHANNEL_KEY]),
            proxyEnabled = it[LOCAL_PROXY_ENABLED_KEY] ?: false,
            proxyUrl = it[LOCAL_PROXY_URL_KEY] ?: "",
            noProxy = it[LOCAL_PROXY_NO_PROXY_KEY] ?: LocalServerManager.DEFAULT_NO_PROXY_LIST,
            allowLan = it[LOCAL_SERVER_ALLOW_LAN_KEY] ?: false,
            username = it[LOCAL_SERVER_USERNAME_KEY] ?: "",
            password = it[LOCAL_SERVER_PASSWORD_KEY] ?: "",
            background = it[LOCAL_SERVER_RUN_IN_BACKGROUND_KEY] ?: true,
            timeoutSec = (it[LOCAL_SERVER_STARTUP_TIMEOUT_SEC_KEY] ?: 30).coerceIn(10, 120),
        )
    }

    suspend fun setLocalServerChannel(channel: dev.minios.ocremote.domain.model.LocalServerChannel) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        dataStore.edit { it[LOCAL_SERVER_CHANNEL_KEY] = channel.argument }
    }

    internal suspend fun setLocalLaunchOptions(config: LocalRuntimeLaunchConfiguration, autoStart: Boolean) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        dataStore.edit {
            it[LOCAL_PROXY_ENABLED_KEY] = config.proxyEnabled
            it[LOCAL_PROXY_URL_KEY] = config.proxyUrl.trim()
            it[LOCAL_PROXY_NO_PROXY_KEY] = config.noProxy.split(',').map(String::trim).filter(String::isNotBlank)
                .joinToString(",").ifBlank { LocalServerManager.DEFAULT_NO_PROXY_LIST }
            it[LOCAL_SERVER_ALLOW_LAN_KEY] = config.allowLan
            it[LOCAL_SERVER_USERNAME_KEY] = config.username.trim()
            it[LOCAL_SERVER_PASSWORD_KEY] = config.password.trim()
            it[LOCAL_SERVER_RUN_IN_BACKGROUND_KEY] = config.background
            it[LOCAL_SERVER_AUTO_START_KEY] = autoStart && config.background
            it[LOCAL_SERVER_STARTUP_TIMEOUT_SEC_KEY] = config.timeoutSec.coerceIn(10, 120)
        }
    }

    val localSetupCompleted: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[LOCAL_SETUP_COMPLETED_KEY] ?: false
    }

    suspend fun setLocalSetupCompleted(completed: Boolean) {
        dataStore.edit { preferences ->
            preferences[LOCAL_SETUP_COMPLETED_KEY] = completed
        }
    }

    /**
     * Whether local runtime should use an outbound proxy. Default: false.
     */
    val localProxyEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[LOCAL_PROXY_ENABLED_KEY] ?: false
    }

    suspend fun setLocalProxyEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[LOCAL_PROXY_ENABLED_KEY] = enabled
        }
    }

    /**
     * Proxy URL for local runtime outbound requests (e.g., http://host:port).
     * Empty string means disabled/not set.
     */
    val localProxyUrl: Flow<String> = dataStore.data.map { preferences ->
        preferences[LOCAL_PROXY_URL_KEY] ?: ""
    }

    suspend fun setLocalProxyUrl(url: String) {
        dataStore.edit { preferences ->
            preferences[LOCAL_PROXY_URL_KEY] = url.trim()
        }
    }

    /**
     * NO_PROXY/NO_PROXY exclusions used by local runtime.
     */
    val localProxyNoProxy: Flow<String> = dataStore.data.map { preferences ->
        preferences[LOCAL_PROXY_NO_PROXY_KEY] ?: LocalServerManager.DEFAULT_NO_PROXY_LIST
    }

    suspend fun setLocalProxyNoProxy(value: String) {
        dataStore.edit { preferences ->
            val normalized = value
                .split(',')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .joinToString(",")
            preferences[LOCAL_PROXY_NO_PROXY_KEY] = if (normalized.isBlank()) {
                LocalServerManager.DEFAULT_NO_PROXY_LIST
            } else {
                normalized
            }
        }
    }

    /**
     * Whether local runtime should bind to all interfaces (0.0.0.0). Default: false.
     */
    val localServerAllowLan: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[LOCAL_SERVER_ALLOW_LAN_KEY] ?: false
    }

    suspend fun setLocalServerAllowLan(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[LOCAL_SERVER_ALLOW_LAN_KEY] = enabled
        }
    }

    /**
     * Optional username used by local runtime server auth.
     * Empty means server default username is used.
     */
    val localServerUsername: Flow<String> = dataStore.data.map { preferences ->
        preferences[LOCAL_SERVER_USERNAME_KEY] ?: ""
    }

    suspend fun setLocalServerUsername(value: String) {
        dataStore.edit { preferences ->
            preferences[LOCAL_SERVER_USERNAME_KEY] = value.trim()
        }
    }

    /**
     * Password used by local runtime server (OPENCODE_SERVER_PASSWORD).
     * Empty means unsecured local server.
     */
    val localServerPassword: Flow<String> = dataStore.data.map { preferences ->
        preferences[LOCAL_SERVER_PASSWORD_KEY] ?: ""
    }

    suspend fun setLocalServerPassword(value: String) {
        dataStore.edit { preferences ->
            preferences[LOCAL_SERVER_PASSWORD_KEY] = value.trim()
        }
    }

    /** V2 always requires authentication. Allocate once, only on an explicit launch. */
    internal suspend fun ensureLocalV2Password(): String {
        dev.minios.ocremote.distribution.DistributionPolicy.requireLocalRuntime()
        var password = ""
        dataStore.edit { preferences ->
            password = preferences[LOCAL_SERVER_PASSWORD_KEY]?.takeIf { it.isNotBlank() }
                ?: java.util.UUID.randomUUID().toString().also { preferences[LOCAL_SERVER_PASSWORD_KEY] = it }
        }
        return password
    }

    /**
     * Whether local runtime start command should run in background via Termux RunCommandService.
     */
    val localServerRunInBackground: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[LOCAL_SERVER_RUN_IN_BACKGROUND_KEY] ?: true
    }

    suspend fun setLocalServerRunInBackground(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[LOCAL_SERVER_RUN_IN_BACKGROUND_KEY] = enabled
        }
    }

    /**
     * Whether to auto-start local runtime on app launch when it is installed but not running.
     */
    val localServerAutoStart: Flow<Boolean> = dataStore.data.map { preferences ->
        dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME && (preferences[LOCAL_SERVER_AUTO_START_KEY] ?: false)
    }

    suspend fun setLocalServerAutoStart(enabled: Boolean) {
        if (!dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME) return
        dataStore.edit { preferences ->
            preferences[LOCAL_SERVER_AUTO_START_KEY] = enabled
        }
    }

    /**
     * Startup timeout (seconds) for waiting local runtime readiness. Default: 30.
     */
    val localServerStartupTimeoutSec: Flow<Int> = dataStore.data.map { preferences ->
        (preferences[LOCAL_SERVER_STARTUP_TIMEOUT_SEC_KEY] ?: 30).coerceIn(10, 120)
    }

    suspend fun setLocalServerStartupTimeoutSec(value: Int) {
        dataStore.edit { preferences ->
            preferences[LOCAL_SERVER_STARTUP_TIMEOUT_SEC_KEY] = value.coerceIn(10, 120)
        }
    }

    /**
     * Hidden model keys for a server. Key format: "providerId:modelId".
     */
    fun hiddenModels(serverId: String): Flow<Set<String>> = dataStore.data.map { preferences ->
        preferences[serverModelHiddenKey(serverId)] ?: emptySet()
    }

    /**
     * Set model visibility for a server.
     * visible=true removes it from hidden set, visible=false adds it.
     */
    suspend fun setModelVisibility(serverId: String, providerId: String, modelId: String, visible: Boolean) {
        val key = "$providerId:$modelId"
        val prefsKey = serverModelHiddenKey(serverId)
        dataStore.edit { preferences ->
            val current = preferences[prefsKey] ?: emptySet()
            preferences[prefsKey] = if (visible) {
                current - key
            } else {
                current + key
            }
        }
    }

    suspend fun syncSettingsSnapshot(): SyncSettings = syncSettingsSnapshotFrom(dataStore.data.first())

    internal fun syncSettingsSnapshotFrom(preferences: Preferences): SyncSettings {
        val fallbackHaptic = hapticPatternForStrength(preferences[HAPTIC_STRENGTH_KEY] ?: "medium")
        val hapticDuration = (preferences[HAPTIC_DURATION_KEY] ?: fallbackHaptic.first).coerceIn(5, 100)
        val hapticAmplitude = (preferences[HAPTIC_AMPLITUDE_KEY] ?: fallbackHaptic.second).coerceIn(1, 255)
        return SyncSettings(
            appLanguage = preferences[LANGUAGE_KEY] ?: "",
            appTheme = preferences[THEME_KEY] ?: "system",
            dynamicColor = dynamicColorEnabled(preferences),
            chatFontSize = preferences[FONT_SIZE_KEY] ?: "medium",
            notificationsEnabled = preferences[NOTIFICATIONS_KEY] ?: true,
            initialMessageCount = preferences[INITIAL_MESSAGE_COUNT_KEY] ?: 50,
            messageHistoryResponseLimitMb =
                (preferences[MESSAGE_HISTORY_RESPONSE_LIMIT_MB_KEY] ?: 24).coerceIn(8, 128),
            recentDirectoryCount = (preferences[RECENT_DIRECTORY_COUNT_KEY] ?: 20).coerceIn(5, 50),
            codeWordWrap = preferences[CODE_WORD_WRAP_KEY] ?: false,
            confirmBeforeSend = preferences[CONFIRM_BEFORE_SEND_KEY] ?: false,
            amoledDark = preferences[AMOLED_DARK_KEY] ?: false,
            compactMessages = preferences[COMPACT_MESSAGES_KEY] ?: false,
            collapseTools = preferences[COLLAPSE_TOOLS_KEY] ?: false,
            hideToolDetails = preferences[HIDE_TOOL_DETAILS_KEY] ?: false,
            expandReasoning = preferences[EXPAND_REASONING_KEY] ?: false,
            showTurnDividers = preferences[SHOW_TURN_DIVIDERS_KEY] ?: true,
            groupSessionsByProject = preferences[GROUP_SESSIONS_BY_PROJECT_KEY] ?: false,
            favoritesEnabled = preferences[FAVORITES_ENABLED_KEY] ?: true,
            categoriesEnabled = preferences[CATEGORIES_ENABLED_KEY] ?: true,
            tabsEnabled = preferences[TABS_ENABLED_KEY] ?: true,
            desktopFullWidthChat = preferences[DESKTOP_FULL_WIDTH_KEY] ?: false,
            hapticFeedback = preferences[HAPTIC_FEEDBACK_KEY] ?: true,
            hapticStrength = when {
                hapticAmplitude < 96 -> "light"
                hapticAmplitude < 208 -> "medium"
                else -> "strong"
            },
            hapticDurationMillis = hapticDuration,
            hapticAmplitude = hapticAmplitude,
            reconnectMode = preferences[RECONNECT_MODE_KEY] ?: "normal",
            backgroundWakeLock = preferences[BACKGROUND_WAKE_LOCK_KEY] ?: false,
            keepScreenOn = preferences[KEEP_SCREEN_ON_KEY] ?: false,
            silentNotifications = preferences[SILENT_NOTIFICATIONS_KEY] ?: false,
            compressImageAttachments = preferences[COMPRESS_IMAGE_ATTACHMENTS_KEY] ?: true,
            imageAttachmentMaxLongSide = preferences[IMAGE_ATTACHMENT_MAX_LONG_SIDE_KEY] ?: 1440,
            imageAttachmentWebpQuality = preferences[IMAGE_ATTACHMENT_WEBP_QUALITY_KEY] ?: 60,
            terminalFontSize = preferences[TERMINAL_FONT_SIZE_KEY] ?: 13f,
            showLocalRuntime = preferences[SHOW_LOCAL_RUNTIME_KEY] ?: true,
            showTerminalPanelHint = preferences[SHOW_TERMINAL_PANEL_HINT_KEY] ?: true,
        )
    }

    internal fun syncSessionCategoriesFrom(preferences: Preferences): List<SessionCategory> {
        return preferences[SESSION_CATEGORIES_KEY]?.let { encoded ->
            runCatching { json.decodeFromString<List<SessionCategory>>(encoded) }.getOrDefault(emptyList())
        }.orEmpty()
    }

    internal fun syncSessionCategoryAssignmentsSnapshotFrom(
        preferences: Preferences,
        serverIds: Collection<String>,
    ): Map<String, Map<String, String>> {
        return serverIds.associateWith { serverId ->
            preferences[serverSessionCategoryKey(serverId)]?.let { encoded ->
                runCatching { json.decodeFromString<Map<String, String>>(encoded) }.getOrDefault(emptyMap())
            }.orEmpty()
        }
    }

    internal fun syncFavoriteSessionIdsFrom(
        preferences: Preferences,
        serverIds: Collection<String>,
    ): Map<String, List<String>> = serverIds.associateWith { serverId ->
        (preferences[serverFavoriteSessionsKey(serverId)] ?: preferences[serverPinnedSessionsKey(serverId)])
            ?.lineSequence()
            ?.filter(String::isNotBlank)
            ?.distinct()
            ?.toList()
            .orEmpty()
    }

    internal fun syncCrossServerFavoriteOrderFrom(
        preferences: Preferences,
        serverIds: Collection<String>,
    ): List<String> {
        val includedServerIds = serverIds.toSet()
        return preferences[CROSS_SERVER_FAVORITE_ORDER_KEY]
            ?.lineSequence()
            ?.filter(String::isNotBlank)
            ?.filter { it.substringBefore(':') in includedServerIds }
            ?.distinct()
            ?.toList()
            .orEmpty()
    }

    internal fun syncFavoriteSessionSnapshotsFrom(
        preferences: Preferences,
        serverIds: Collection<String>,
    ): Map<String, FavoriteSessionSnapshot> {
        val includedServerIds = serverIds.toSet()
        return preferences[FAVORITE_SESSION_SNAPSHOTS_KEY]?.let { encoded ->
            runCatching { json.decodeFromString<Map<String, FavoriteSessionSnapshot>>(encoded) }
                .getOrDefault(emptyMap())
        }.orEmpty().filterKeys { it.substringBefore(':') in includedServerIds }
    }

    internal fun syncHiddenModelsFrom(
        preferences: Preferences,
        serverIds: Collection<String>,
    ): Map<String, Set<String>> = serverIds.associateWith { serverId ->
        preferences[serverModelHiddenKey(serverId)] ?: emptySet()
    }

    internal fun applySyncSettingsTo(
        preferences: MutablePreferences,
        settings: SyncSettings,
        categories: List<SessionCategory>,
    ) {
        preferences[LANGUAGE_KEY] = settings.appLanguage
        preferences[THEME_KEY] = settings.appTheme
        preferences[DYNAMIC_COLOR_KEY] = settings.dynamicColor
        preferences[FONT_SIZE_KEY] = settings.chatFontSize
        preferences[NOTIFICATIONS_KEY] = settings.notificationsEnabled
        preferences[INITIAL_MESSAGE_COUNT_KEY] = settings.initialMessageCount
        preferences[MESSAGE_HISTORY_RESPONSE_LIMIT_MB_KEY] = settings.messageHistoryResponseLimitMb.coerceIn(8, 128)
        preferences[RECENT_DIRECTORY_COUNT_KEY] = settings.recentDirectoryCount.coerceIn(5, 50)
        preferences[CODE_WORD_WRAP_KEY] = settings.codeWordWrap
        preferences[CONFIRM_BEFORE_SEND_KEY] = settings.confirmBeforeSend
        preferences[AMOLED_DARK_KEY] = settings.amoledDark
        preferences[COMPACT_MESSAGES_KEY] = settings.compactMessages
        preferences[COLLAPSE_TOOLS_KEY] = settings.collapseTools
        settings.hideToolDetails?.let { preferences[HIDE_TOOL_DETAILS_KEY] = it }
        preferences[EXPAND_REASONING_KEY] = settings.expandReasoning
        preferences[SHOW_TURN_DIVIDERS_KEY] = settings.showTurnDividers
        preferences[GROUP_SESSIONS_BY_PROJECT_KEY] = settings.groupSessionsByProject
        preferences[FAVORITES_ENABLED_KEY] = settings.favoritesEnabled
        preferences[CATEGORIES_ENABLED_KEY] = settings.categoriesEnabled
        preferences[TABS_ENABLED_KEY] = settings.tabsEnabled
        preferences[DESKTOP_FULL_WIDTH_KEY] = settings.desktopFullWidthChat
        preferences[HAPTIC_FEEDBACK_KEY] = settings.hapticFeedback
        preferences[HAPTIC_STRENGTH_KEY] = settings.hapticStrength
        val fallbackHaptic = hapticPatternForStrength(settings.hapticStrength)
        preferences[HAPTIC_DURATION_KEY] =
            (settings.hapticDurationMillis ?: fallbackHaptic.first).coerceIn(5, 100)
        preferences[HAPTIC_AMPLITUDE_KEY] =
            (settings.hapticAmplitude ?: fallbackHaptic.second).coerceIn(1, 255)
        preferences[RECONNECT_MODE_KEY] = settings.reconnectMode
        preferences[BACKGROUND_WAKE_LOCK_KEY] = settings.backgroundWakeLock
        preferences[KEEP_SCREEN_ON_KEY] = settings.keepScreenOn
        preferences[SILENT_NOTIFICATIONS_KEY] = settings.silentNotifications
        preferences[COMPRESS_IMAGE_ATTACHMENTS_KEY] = settings.compressImageAttachments
        preferences[IMAGE_ATTACHMENT_MAX_LONG_SIDE_KEY] = settings.imageAttachmentMaxLongSide.coerceIn(0, 4096)
        preferences[IMAGE_ATTACHMENT_WEBP_QUALITY_KEY] = settings.imageAttachmentWebpQuality.coerceIn(1, 100)
        preferences[TERMINAL_FONT_SIZE_KEY] = settings.terminalFontSize.coerceIn(6f, 20f)
        settings.showLocalRuntime?.let { preferences[SHOW_LOCAL_RUNTIME_KEY] = it }
        settings.showTerminalPanelHint?.let { preferences[SHOW_TERMINAL_PANEL_HINT_KEY] = it }
        preferences[SESSION_CATEGORIES_KEY] = json.encodeToString(categories)
    }

    internal fun applySyncSessionCategoryAssignmentsTo(
        preferences: MutablePreferences,
        assignments: Map<String, Map<String, String>>,
        serverIdMapping: Map<String, String>,
    ) {
        serverIdMapping.forEach { (remoteServerId, localServerId) ->
            preferences[serverSessionCategoryKey(localServerId)] = json.encodeToString(
                assignments[remoteServerId].orEmpty(),
            )
        }
    }

    internal fun applySyncSessionCollectionsTo(
        preferences: MutablePreferences,
        favoriteSessionIds: Map<String, List<String>>?,
        crossServerFavoriteOrder: List<String>?,
        favoriteSessionSnapshots: Map<String, FavoriteSessionSnapshot>?,
        hiddenModels: Map<String, Set<String>>?,
        serverIdMapping: Map<String, String>,
    ) {
        favoriteSessionIds?.let { favorites ->
            serverIdMapping.forEach { (remoteServerId, localServerId) ->
                preferences[serverFavoriteSessionsKey(localServerId)] = favorites[remoteServerId]
                    .orEmpty()
                    .filter(String::isNotBlank)
                    .distinct()
                    .joinToString("\n")
                preferences.remove(serverPinnedSessionsKey(localServerId))
            }
        }
        hiddenModels?.let { models ->
            serverIdMapping.forEach { (remoteServerId, localServerId) ->
                preferences[serverModelHiddenKey(localServerId)] = models[remoteServerId].orEmpty()
            }
        }
        crossServerFavoriteOrder?.let { order ->
            val mappedLocalIds = serverIdMapping.values.toSet()
            val preservedLocalOnly = preferences[CROSS_SERVER_FAVORITE_ORDER_KEY]
                ?.lineSequence()
                ?.filter(String::isNotBlank)
                ?.filterNot { it.substringBefore(':') in mappedLocalIds }
                .orEmpty()
            val mapped = order.mapNotNull { remapServerScopedKey(it, serverIdMapping) }
            preferences[CROSS_SERVER_FAVORITE_ORDER_KEY] = (mapped + preservedLocalOnly).distinct().joinToString("\n")
        }
        favoriteSessionSnapshots?.let { snapshots ->
            val mappedLocalIds = serverIdMapping.values.toSet()
            val current = preferences[FAVORITE_SESSION_SNAPSHOTS_KEY]?.let { encoded ->
                runCatching { json.decodeFromString<Map<String, FavoriteSessionSnapshot>>(encoded) }
                    .getOrDefault(emptyMap())
            }.orEmpty()
            val preservedLocalOnly = current.filterKeys { it.substringBefore(':') !in mappedLocalIds }
            val mapped = snapshots.mapNotNull { (key, snapshot) ->
                remapServerScopedKey(key, serverIdMapping)?.let { it to snapshot }
            }.toMap()
            preferences[FAVORITE_SESSION_SNAPSHOTS_KEY] = json.encodeToString(preservedLocalOnly + mapped)
        }
    }

    internal fun updateSynchronousLocale(language: String) {
        context.getSharedPreferences(LOCALE_PREFS, Context.MODE_PRIVATE).edit()
            .putString(LOCALE_PREFS_KEY, language)
            .apply()
    }
}
