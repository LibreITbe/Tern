package dev.tern.beta.today

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.vector.ImageVector
import dev.tern.beta.ui.Nav
import dev.tern.beta.ui.TernIcons
import dev.tern.beta.ui.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A smart view the shell can list (Mail's drawer, Today's tiles). [title] is translated
 * when read; [icon] is a name from Tern's icon set ([TernIcons]). The view's own back
 * arrow calls [Nav.back]. [visible] says whether to list it now (Notes only while there
 * are notes); null = always.
 */
class SmartView(
    val key: String,
    private val titleKey: String,
    val icon: String,
    val visible: StateFlow<Boolean>? = null,
    val content: @Composable (Nav) -> Unit,
) {
    val title: String get() = tr(titleKey)
    val image: ImageVector get() = TernIcons.get(icon)
}

/** Whether any conversation note exists (the Notes view is listed only then). */
object NotesPresence {
    private val _has = MutableStateFlow(false)
    val has: StateFlow<Boolean> = _has

    suspend fun reload() {
        _has.value = runCatching { Notes.all().isNotEmpty() }.getOrDefault(_has.value)
    }
}

object SmartViews {
    val all: List<SmartView> = listOf(
        SmartView("newsletters", "Newsletters", "book") { NewslettersScreen(it) },
        SmartView("orders", "Orders & trips", "archive") { OrdersScreen(it) },
        SmartView("bills", "Bills & renewals", "file") { BillsScreen(it) },
        SmartView("triage", "Triage", "sparkle") { TriageScreen(it) },
        SmartView("notes", "Notes", "note", visible = NotesPresence.has) { NotesScreen(it) },
        SmartView("attachments", "Attachments", "paperclip") { AttachmentsScreen(it) },
        SmartView("cleanup", "Clean up", "broom") { CleanUpScreen(it) },
        SmartView("stats", "Statistics", "chart") { StatsScreen(it) },
        SmartView("spaces", "Spaces", "compass") { SpacesScreen(it) },
    )

    fun byKey(key: String): SmartView? = all.firstOrNull { it.key == key }

    /**
     * The views to list now (hidden ones left out), kept current while on screen: Notes
     * appears once a note exists and goes when the last one is removed.
     */
    @Composable
    fun shown(): List<SmartView> {
        val notes by NotesPresence.has.collectAsState()
        LaunchedEffect(Unit) { Notes.changed.collect { NotesPresence.reload() } }
        return all.filter { v -> if (v.key == "notes") notes else v.visible?.value ?: true }
    }
}
