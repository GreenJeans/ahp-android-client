package dev.ahpclient.data

import dev.ahpclient.state.AiProviderKind
import dev.ahpclient.state.GoogleAiConfig
import dev.ahpclient.state.QuickReplies
import dev.ahpclient.state.QuickReplyMode
import dev.ahpclient.state.SessionFilter
import dev.ahpclient.state.SessionGrouping
import dev.ahpclient.state.SessionOrdering
import dev.ahpclient.state.SessionShowScope
import dev.ahpclient.state.TextScale
import dev.ahpclient.state.ThemeMode
import dev.ahpclient.state.WrapView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Platform-neutral synchronous key-value store backing [UiSettings] (`SharedPreferences` on Android, `NSUserDefaults` on iOS).
 */
interface KeyValueStore {
    fun getFloat(key: String, defaultValue: Float): Float
    fun putFloat(key: String, value: Float)
    fun getString(key: String, defaultValue: String? = null): String?
    fun putString(key: String, value: String)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun contains(key: String): Boolean
    fun remove(key: String)
}

/**
 * How the app looks: the text size in chats, the colours, whether the screen stays on while an agent works, whether session rows name their host, quick-reply
 * suggestion mode, whether long lines wrap in each kind of view, and the saved session-list filter choices. Plain preferences, not secrets; read at once so the first frame
 * already has them.
 */
class UiSettings(private val prefs: KeyValueStore) {
    private val _textScale = MutableStateFlow(TextScale.clamp(prefs.getFloat(TEXT_SCALE, TextScale.DEFAULT)))
    private val _theme = MutableStateFlow(ThemeMode.of(prefs.getString(THEME, null)))
    private val _keepAwake = MutableStateFlow(prefs.getBoolean(KEEP_AWAKE, false))
    private val _showHostOnSessions = MutableStateFlow(prefs.getBoolean(SHOW_HOST_ON_SESSIONS, false))
    private val _quickReplyMode = MutableStateFlow(QuickReplyMode.of(prefs.getString(QUICK_REPLY_MODE, null)))
    private val _googleAiConfig = MutableStateFlow(
        run {
            val kind = AiProviderKind.of(prefs.getString(GOOGLE_AI_PROVIDER_KIND, null))
            GoogleAiConfig(
                enabled = prefs.getBoolean(GOOGLE_AI_ENABLED, false),
                providerKind = kind,
                baseUrl = prefs.getString(GOOGLE_AI_BASE_URL, null)?.takeIf { it.isNotBlank() } ?: kind.defaultBaseUrl,
                modelName = prefs.getString(GOOGLE_AI_MODEL, null)?.trim().orEmpty(),
                systemPrompt = prefs.getString(GOOGLE_AI_SYSTEM_PROMPT, null)?.takeIf { it.isNotBlank() } ?: QuickReplies.DEFAULT_SYSTEM_PROMPT,
                hasApiKey = prefs.getBoolean(GOOGLE_AI_HAS_KEY, false),
            )
        },
    )
    private val _lineWrap = MutableStateFlow(WrapView.entries.associateWith { prefs.getBoolean(wrapKey(it), it.wrapsByDefault) })
    private val _sessionFilter = MutableStateFlow(
        SessionFilter(
            ordering = SessionOrdering.of(prefs.getString(FILTER_ORDERING, null)),
            grouping = SessionGrouping.of(prefs.getString(FILTER_GROUPING, null)),
            showScope = SessionShowScope.of(prefs.getString(FILTER_SHOW_SCOPE, null)),
            showExternal = prefs.getBoolean(FILTER_SHOW_EXTERNAL, SessionFilter.DEFAULT.showExternal),
            showDone = prefs.getBoolean(FILTER_SHOW_DONE, SessionFilter.DEFAULT.showDone),
            condensed = prefs.getBoolean(FILTER_CONDENSED, SessionFilter.DEFAULT.condensed),
        ),
    )

    val textScale: StateFlow<Float> = _textScale.asStateFlow()
    val theme: StateFlow<ThemeMode> = _theme.asStateFlow()
    val keepAwake: StateFlow<Boolean> = _keepAwake.asStateFlow()

    /** Whether every session row says which host the session is on ("Show host on sessions"). Off unless the person turns it on. */
    val showHostOnSessions: StateFlow<Boolean> = _showHostOnSessions.asStateFlow()
    val quickReplyMode: StateFlow<QuickReplyMode> = _quickReplyMode.asStateFlow()
    val googleAiConfig: StateFlow<GoogleAiConfig> = _googleAiConfig.asStateFlow()
    val sessionFilter: StateFlow<SessionFilter> = _sessionFilter.asStateFlow()

    /** Whether each kind of view wraps long lines; every kind is always in the map. */
    val lineWrap: StateFlow<Map<WrapView, Boolean>> = _lineWrap.asStateFlow()

    init {
        // Links used to open in a browser the person chose; the setting is gone, so its stored package is not left behind.
        if (prefs.contains(BROWSER)) prefs.remove(BROWSER)
    }

    fun setTextScale(scale: Float) {
        val clamped = TextScale.round(scale)
        _textScale.value = clamped
        prefs.putFloat(TEXT_SCALE, clamped)
    }

    fun setTheme(mode: ThemeMode) {
        _theme.value = mode
        prefs.putString(THEME, mode.name)
    }

    fun setKeepAwake(on: Boolean) {
        _keepAwake.value = on
        prefs.putBoolean(KEEP_AWAKE, on)
    }

    fun setShowHostOnSessions(on: Boolean) {
        _showHostOnSessions.value = on
        prefs.putBoolean(SHOW_HOST_ON_SESSIONS, on)
    }

    fun setQuickReplyMode(mode: QuickReplyMode) {
        _quickReplyMode.value = mode
        prefs.putString(QUICK_REPLY_MODE, mode.name)
    }

    fun setLineWrap(view: WrapView, on: Boolean) {
        _lineWrap.update { it + (view to on) }
        prefs.putBoolean(wrapKey(view), on)
    }

    fun setGoogleAiConfig(config: GoogleAiConfig) {
        val normalized = config.copy(
            baseUrl = config.baseUrl.trim().ifEmpty { config.providerKind.defaultBaseUrl },
            modelName = config.modelName.trim(),
            systemPrompt = config.systemPrompt.trim().ifEmpty { QuickReplies.DEFAULT_SYSTEM_PROMPT },
        )
        _googleAiConfig.value = normalized
        prefs.putBoolean(GOOGLE_AI_ENABLED, normalized.enabled)
        prefs.putString(GOOGLE_AI_PROVIDER_KIND, normalized.providerKind.name)
        prefs.putString(GOOGLE_AI_BASE_URL, normalized.baseUrl)
        prefs.putString(GOOGLE_AI_MODEL, normalized.modelName)
        prefs.putString(GOOGLE_AI_SYSTEM_PROMPT, normalized.systemPrompt)
        prefs.putBoolean(GOOGLE_AI_HAS_KEY, normalized.hasApiKey)
    }

    fun setSessionFilter(filter: SessionFilter) {
        _sessionFilter.value = filter
        prefs.putString(FILTER_ORDERING, filter.ordering.name)
        prefs.putString(FILTER_GROUPING, filter.grouping.name)
        prefs.putString(FILTER_SHOW_SCOPE, filter.showScope.name)
        prefs.putBoolean(FILTER_SHOW_EXTERNAL, filter.showExternal)
        prefs.putBoolean(FILTER_SHOW_DONE, filter.showDone)
        prefs.putBoolean(FILTER_CONDENSED, filter.condensed)
    }

    private companion object {
        const val TEXT_SCALE = "text_scale"
        const val THEME = "theme"
        const val KEEP_AWAKE = "keep_awake"
        const val SHOW_HOST_ON_SESSIONS = "show_host_on_sessions"
        const val QUICK_REPLY_MODE = "quick_reply_mode"
        const val GOOGLE_AI_ENABLED = "google_ai_enabled"
        const val GOOGLE_AI_PROVIDER_KIND = "google_ai_provider_kind"
        const val GOOGLE_AI_BASE_URL = "google_ai_base_url"
        const val GOOGLE_AI_MODEL = "google_ai_model"
        const val GOOGLE_AI_SYSTEM_PROMPT = "google_ai_system_prompt"
        const val GOOGLE_AI_HAS_KEY = "google_ai_has_key"
        const val BROWSER = "browser"
        const val FILTER_ORDERING = "filter_ordering"
        const val FILTER_GROUPING = "filter_grouping"
        const val FILTER_SHOW_SCOPE = "filter_show_scope"
        const val FILTER_SHOW_EXTERNAL = "filter_show_external"
        const val FILTER_SHOW_DONE = "filter_show_done"
        const val FILTER_CONDENSED = "filter_condensed"

        fun wrapKey(view: WrapView) = "wrap_${view.key}"
    }
}
