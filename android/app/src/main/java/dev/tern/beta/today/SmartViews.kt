package dev.tern.beta.today

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import dev.tern.beta.ui.Nav
import dev.tern.beta.ui.TernIcons
import dev.tern.beta.ui.tr

/**
 * A smart view the shell can list (Mail's drawer, Today's tiles). [title] is translated
 * when read; [icon] is a name from Tern's icon set ([TernIcons]). The view's own back
 * arrow calls [Nav.back].
 */
class SmartView(val key: String, private val titleKey: String, val icon: String, val content: @Composable (Nav) -> Unit) {
    val title: String get() = tr(titleKey)
    val image: ImageVector get() = TernIcons.get(icon)
}

object SmartViews {
    val all: List<SmartView> = listOf(
        SmartView("newsletters", "Newsletters", "book") { NewslettersScreen(it) },
        SmartView("orders", "Orders & trips", "archive") { OrdersScreen(it) },
        SmartView("bills", "Bills & renewals", "file") { BillsScreen(it) },
        SmartView("triage", "Triage", "sparkle") { TriageScreen(it) },
        SmartView("notes", "Notes", "note") { NotesScreen(it) },
        SmartView("attachments", "Attachments", "paperclip") { AttachmentsScreen(it) },
        SmartView("cleanup", "Clean up", "broom") { CleanUpScreen(it) },
        SmartView("stats", "Statistics", "chart") { StatsScreen(it) },
        SmartView("spaces", "Spaces", "compass") { SpacesScreen(it) },
    )

    fun byKey(key: String): SmartView? = all.firstOrNull { it.key == key }
}
