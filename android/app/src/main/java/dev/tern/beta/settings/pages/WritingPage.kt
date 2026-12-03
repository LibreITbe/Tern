package dev.tern.beta.settings.pages

import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.rem
import dev.tern.beta.ui.tr
import dev.tern.core.jmap.TernJson
import dev.tern.core.model.Identity
import dev.tern.core.settings.ReplyPosition

/** Settings › Writing (Settings.svelte `tab === "writing"`): send from, replies, spelling, undo send. */
@Composable
fun WritingPage() {
    val s by Prefs.value.collectAsState()
    val app = TernApp.instance
    val accounts by app.db.accounts().all().collectAsState(emptyList())
    val rows by app.db.mail().allIdentities().collectAsState(emptyList())
    val several = accounts.size > 1
    val order = accounts.mapIndexed { i, a -> a.key to i }.toMap()
    // "account|identity id", in account order (the desktop's `identities`).
    val identities = rows.filter { it.account in order }
        .mapNotNull { r -> runCatching { TernJson.decodeFromString<Identity>(r.data) }.getOrNull()?.let { Triple(r.account, it, "${r.account}|${it.id}") } }
        .sortedWith(compareBy({ order[it.first] }, { it.second.email.lowercase() }))
    fun label(i: Identity) = if (i.name.isNotBlank() && i.name != i.email) "${i.name} <${i.email}>" else i.email
    fun accountLabel(key: String) = accounts.firstOrNull { it.key == key }?.let { it.displayName.ifBlank { it.username } } ?: key
    val onlyOne = !several && identities.size == 1
    // Accepts the old format (identity id only).
    val current = s.defaultIdentity?.let { v -> if ('|' in v) v else identities.firstOrNull { it.second.id == v }?.third } ?: ""
    val first = when {
        several -> tr("The account I'm looking at")
        identities.isNotEmpty() -> label(identities[0].second)
        else -> tr("Default")
    }
    val options = listOf("" to first) + if (onlyOne) emptyList() else identities.map { (acc, i, v) ->
        v to (label(i) + if (several) " (${accountLabel(acc)})" else "")
    }
    SettingRow(tr("Send from")) {
        Select(options, if (onlyOne) "" else current, { v -> Prefs.update { it.copy(defaultIdentity = v.ifEmpty { null }) } }, Modifier.widthIn(max = 24.rem))
    }
    SettingRow(tr("When replying")) {
        Segmented(
            listOf(ReplyPosition.ABOVE to tr("Write above the quote"), ReplyPosition.BELOW to tr("Write below")),
            s.replyPosition, { v -> Prefs.update { it.copy(replyPosition = v) } },
        )
    }
    CheckLine(tr("Quote the original message in replies"), s.includeQuote) { v -> Prefs.update { it.copy(includeQuote = v) } }
    CheckLine(tr("Underline spelling mistakes while writing"), s.spellCheck) { v -> Prefs.update { it.copy(spellCheck = v) } }
    SettingRow(tr("Undo send"), divider = false) {
        Segmented(listOf(0 to tr("Off"), 5 to "5 s", 10 to "10 s", 20 to "20 s", 30 to "30 s"), s.undoSendSecs, { v ->
            Prefs.update { it.copy(undoSendSecs = v) }
        })
    }
}
