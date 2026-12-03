package dev.tern.beta.settings.pages

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import dev.tern.beta.TernApp
import dev.tern.beta.settings.Invoices
import dev.tern.beta.settings.Prefs
import dev.tern.beta.ui.*
import dev.tern.core.jmap.Cap
import dev.tern.core.settings.InvoiceCollector
import kotlinx.coroutines.launch

/** InvoiceSettings.svelte (Settings › Filters): file incoming invoices in Files, optionally forward them. */
@Composable
fun InvoiceSection() {
    val tk = LocalTokens.current
    val s by Prefs.value.collectAsState()
    val c = s.invoices
    val all by TernApp.instance.db.accounts().all().collectAsState(emptyList())
    val own = all.filter { it.sharedFrom == null && Cap.FILENODE in it.capabilities }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var folder by remember(c.folder) { mutableStateOf(c.folder) }
    var forwardTo by remember(c.forwardTo) { mutableStateOf(c.forwardTo) }

    fun collect(days: Int, quiet: Boolean = false) {
        busy = true; result = null
        scope.launch {
            try {
                var total = 0
                for (a in own) total += Invoices.collectEarlier(a.key, days)
                if (!quiet || total > 0) result = tn("{n} invoice filed.", "{n} invoices filed.", total)
            } catch (e: Exception) {
                if (!quiet) result = errorText(e)
            } finally { busy = false }
        }
    }
    fun set(change: (InvoiceCollector) -> InvoiceCollector) {
        val switchedOn = change(c).enabled && !c.enabled
        Prefs.update { it.copy(invoices = change(it.invoices)) }
        // Look at today's mail right away (then after every sync).
        if (switchedOn) collect(1, quiet = true)
    }

    Label(tr("Invoice collector"))
    SwitchLine(tr("File incoming invoices in Files automatically"), c.enabled, enabled = own.isNotEmpty()) { v -> set { it.copy(enabled = v) } }
    Hint(
        tr("A message with a PDF and a word like invoice, factuur or facture in its subject or file name counts. The PDF goes to {folder}/year/month; nothing is uploaded again.", "folder" to c.folder) +
            if (own.size > 1) " " + tr("For every account with Files: {accounts}.", "accounts" to own.joinToString(", ") { accountLabel(it) }) else "",
    )
    if (own.isEmpty()) {
        Hint(tr("None of your accounts has Files."))
        return
    }
    if (!c.enabled) return
    Field(folder, { folder = it }, Modifier.fillMaxWidth(), label = tr("Folder"))
    Spacer(Modifier.height(0.5.rem))
    Field(forwardTo, { forwardTo = it.trim() }, Modifier.fillMaxWidth(), label = tr("Also forward to"),
        placeholder = tr("e.g. your accountant (optional)"), keyboard = KeyboardType.Email)
    Row(Modifier.padding(top = 0.5.rem)) {
        Btn(tr("Save"), { set { it.copy(folder = folder, forwardTo = forwardTo) } }, kind = Kind.SECONDARY, small = true,
            enabled = folder != c.folder || forwardTo != c.forwardTo)
    }
    Text(tr("Collect earlier invoices too:"), color = tk.muted, fontSize = 0.88.remSp, modifier = Modifier.padding(top = 0.8.rem, bottom = 0.3.rem))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
        Btn(tr("Last 3 months"), { collect(92) }, kind = Kind.SECONDARY, small = true, enabled = !busy)
        Btn(tr("Last year"), { collect(366) }, kind = Kind.SECONDARY, small = true, enabled = !busy)
    }
    if (busy) Text(tr("Collecting…"), color = tk.muted, fontSize = 0.88.remSp, modifier = Modifier.padding(top = 0.3.rem))
    else result?.let { Text(it, color = tk.muted, fontSize = 0.88.remSp, modifier = Modifier.padding(top = 0.3.rem)) }
}
