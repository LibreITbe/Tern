package dev.tern.beta.settings

import dev.tern.beta.TernApp
import dev.tern.beta.store.SettingRow
import dev.tern.beta.ui.I18n
import dev.tern.beta.ui.Looks
import dev.tern.beta.ui.Style
import dev.tern.core.settings.Settings
import dev.tern.core.settings.SettingsJson
import dev.tern.core.settings.Theme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The preferences (`tern_core::Settings`, same JSON as the desktop app), stored in the `setting` table. */
object Prefs {
    private const val KEY = "settings"
    private val _value = MutableStateFlow(Settings())
    val value: StateFlow<Settings> = _value
    val current: Settings get() = _value.value

    suspend fun load() {
        val raw = TernApp.instance.db.settings().get(KEY)
        val s = raw?.let { runCatching { SettingsJson.decodeFromString<Settings>(it) }.getOrNull() } ?: Settings()
        apply(s.normalized())
    }

    fun update(change: (Settings) -> Settings) {
        val before = current
        val s = change(current).normalized()
        apply(s)
        SettingsSync.changed(before, s)
        TernApp.instance.scope.launch {
            TernApp.instance.db.settings().put(SettingRow(KEY, SettingsJson.encodeToString(Settings.serializer(), s)))
        }
    }

    /** Preferences that came from another device (no upload back). */
    fun applyFromSync(s: Settings) {
        val n = s.normalized()
        apply(n)
        TernApp.instance.scope.launch {
            TernApp.instance.db.settings().put(SettingRow(KEY, SettingsJson.encodeToString(Settings.serializer(), n)))
        }
    }

    private fun apply(s: Settings) {
        _value.value = s
        Looks.style.value = Style.of(s.style)
        Looks.theme.value = when (s.theme) { Theme.LIGHT -> "light"; Theme.DARK -> "dark"; else -> "system" }
        Looks.accent.value = s.accent
        Looks.textScale.value = s.textScale / 100f
        Looks.compact.value = s.density == dev.tern.core.settings.Density.COMPACT
        val before = I18n.lang.value
        I18n.setLanguage(s.language)
        // The home-screen widget is worded in Tern's language: redraw it after a switch.
        if (I18n.lang.value != before) runCatching { dev.tern.beta.widget.TernWidget.refresh(dev.tern.beta.TernApp.instance) }
    }
}
