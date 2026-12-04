package dev.tern.beta.today

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.TernApp
import dev.tern.beta.ui.*
import dev.tern.core.jmap.emailsFull
import dev.tern.core.mail.PAID
import dev.tern.core.text.Bill
import dev.tern.core.text.Renewal
import dev.tern.core.text.parseBill
import dev.tern.core.text.parseRenewal
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Currency

data class BillItem(val row: Row, val bill: Bill, val paid: Boolean) {
    val key get() = "${row.account}|${row.summary.id}"
    val dueAt: Long? get() = bill.due?.let { runCatching { LocalDate.parse(it).atStartOfDay(ZoneId.systemDefault()).toEpochSecond() }.getOrNull() }
    /** Overdue or due within a week (Today's card). */
    fun dueSoon(now: Long) = !paid && dueAt?.let { it < now + 7 * 86_400 } == true
}

data class RenewalItem(val row: Row, val renewal: Renewal) {
    val key get() = "${row.account}|${row.summary.id}|r"
}

data class Money(val bills: List<BillItem>, val renewals: List<RenewalItem>, val unread: Int)

/** Port of `money.rs`: bills and renewals read from cached mail (subject word, then the text). */
internal object MoneyData {
    private val BILL_WORDS = listOf(
        "factuur", "facturen", "invoice", "rechnung", "facture", "nota ", "betalingsherinnering", "herinnering",
        "aanmaning", "payment reminder", "rappel", "mahnung", "afrekening", "te betalen", "amount due",
    )
    private val CONTRACT_WORDS = listOf(
        "contract", "overeenkomst", "agreement", "abonnement", "subscription", "renewal", "verlenging", "vernieuwing",
        "polis", "verzekering", "insurance", "lidmaatschap", "membership", "licentie", "license", "licence",
    )
    private const val BILL_DAYS = 180L
    private const val CONTRACT_DAYS = 400L
    const val HIDDEN = "today:moneyHidden"

    private suspend fun candidates(words: List<String>, days: Long): List<Row> {
        val cond = words.joinToString(" OR ") { "instr(lower(e.subject), ?) > 0" }
        return Db.rows(
            """SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt FROM email e
               JOIN account a ON a.key = e.account AND a.sharedFrom IS NULL
               WHERE e.receivedAt >= ? AND ($cond) AND NOT EXISTS (
                 SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId
                 WHERE m.account = e.account AND m.emailId = e.id AND b.role IN ('sent', 'drafts', 'trash', 'junk', 'scheduled'))
               ORDER BY e.receivedAt DESC LIMIT 200""",
            nowSecs() - days * 86_400, *words.toTypedArray(),
        )
    }

    suspend fun load(): Money {
        val bills = candidates(BILL_WORDS, BILL_DAYS)
        val contracts = candidates(CONTRACT_WORDS, CONTRACT_DAYS)
        val all = (bills + contracts).distinctBy { it.key }
        val texts = HashMap<String, String>()
        var unread = 0
        for ((account, list) in all.groupBy { it.account }) {
            val bodies = Db.bodies(account, list.map { it.summary.id })
            for (r in list) {
                val b = bodies[r.summary.id]
                if (b == null) unread++ else texts[r.key] = r.summary.subject + "\n" + textOf(b)
            }
        }
        val billItems = bills.mapNotNull { r ->
            val bill = texts[r.key]?.let(::parseBill) ?: return@mapNotNull null
            BillItem(r, bill, r.summary.labels.any { it.equals(PAID, true) })
        }
        val renewals = contracts.mapNotNull { r -> texts[r.key]?.let(::parseRenewal)?.let { RenewalItem(r, it) } }
            .filter { it.renewal.date >= LocalDate.now().minusDays(1).toString() }
            .distinctBy { it.renewal.date + it.row.summary.from.firstOrNull()?.email }
        return Money(billItems, renewals.sortedBy { it.renewal.cancelBy ?: it.renewal.date }, unread)
    }

    /** Fetches (≤ 15 per account) candidate bodies not cached yet, so their text can be read. */
    suspend fun refresh() {
        val app = TernApp.instance
        val all = (candidates(BILL_WORDS, BILL_DAYS) + candidates(CONTRACT_WORDS, CONTRACT_DAYS)).distinctBy { it.key }
        for ((account, list) in all.groupBy { it.account }) {
            val cached = Db.bodies(account, list.map { it.summary.id }).keys
            val missing = list.map { it.summary.id }.filter { it !in cached }.take(15)
            if (missing.isEmpty()) continue
            runCatching {
                val full = app.accounts.withEngine(account) { it.client.emailsFull(missing) }
                for (f in full) app.accounts.store.putBody(account, f)
            }
        }
    }
}

internal fun money(cents: Long?, currency: String): String {
    cents ?: return tr("amount?")
    val f = NumberFormat.getCurrencyInstance(I18n.locale)
    runCatching { f.currency = Currency.getInstance(currency) }
    return f.format(cents / 100.0)
}

internal fun copy(ctx: Context, text: String) {
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Tern", text))
}

/** A bill on Today's card. */
@Composable
internal fun BillLine(b: BillItem, now: Long, onOpen: () -> Unit) {
    val tk = LocalTokens.current
    val who = b.row.summary.from.firstOrNull()
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onOpen).padding(horizontal = 6.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(who?.name, who?.email ?: "", 30)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(who?.display ?: b.row.summary.subject, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(dueText(b, now), color = if ((b.dueAt ?: Long.MAX_VALUE) < startOfToday()) tk.danger else tk.muted, fontSize = 13.sp)
        }
        Text(money(b.bill.amount, b.bill.currency), fontWeight = FontWeight.SemiBold)
    }
}

private fun dueText(b: BillItem, now: Long): String {
    val due = b.dueAt ?: return tr("no due date found")
    val today = startOfToday()
    return when {
        due < today -> tn("{n} day overdue", "{n} days overdue", ((today - due) / 86_400).toInt().coerceAtLeast(1))
        due < today + 86_400 -> tr("due today")
        else -> tn("due in {n} day", "due in {n} days", ((due - today) / 86_400).toInt())
    }
}

@Composable
fun BillsScreen(nav: Nav) {
    val tk = LocalTokens.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<Money?>(null) }
    var hidden by remember { mutableStateOf(emptyList<String>()) }
    var reading by remember { mutableStateOf(false) }
    var showPaid by remember { mutableStateOf(false) }
    val now = nowSecs()
    suspend fun load() { hidden = Db.strings(MoneyData.HIDDEN); data = MoneyData.load() }
    suspend fun lookAgain() {
        reading = true
        runCatching { MoneyData.refresh() }
        load()
        reading = false
    }
    LaunchedEffect(Unit) {
        load()
        lookAgain()
    }
    OnSynced { load() }
    fun hide(key: String) { hidden = hidden + key; scope.launch { Db.putStrings(MoneyData.HIDDEN, hidden.takeLast(500)) } }

    fun addTask(r: RenewalItem) {
        val subject = r.row.summary.subject.ifBlank { r.row.summary.from.firstOrNull()?.display ?: "" }
        val by = r.renewal.cancelBy ?: r.renewal.date
        scope.launch {
            runCatching {
                dev.tern.beta.calendar.CalendarData.saveTask(r.row.account, dev.tern.core.calendar.Task(
                    title = tr("Cancel or renew: {subject}", "subject" to subject),
                    due = "${by.take(10)}T09:00:00",
                    description = "${r.renewal.phrase}\nEmail: \"${r.row.summary.subject}\"",
                ))
            }.onSuccess { nav.toast(tr("Added to your tasks.")) }.onFailure { nav.toast(translateMessage(it.message ?: "error")) }
        }
    }

    ViewScaffold(tr("Bills & renewals"), nav, subtitle = tr("Read from your invoices and contracts on this device. Always check before you pay."), actions = {
        if (!reading) IconAction("refresh", tr("Look again")) { scope.launch { lookAgain() } }
    }) {
        val d = data
        if (d == null) { item { Loading() }; return@ViewScaffold }
        if (reading) item { Muted(tr("Reading new invoices and contracts…"), Modifier.padding(4.dp)) }
        val open = d.bills.filter { !it.paid && it.key !in hidden }.sortedBy { it.dueAt ?: Long.MAX_VALUE }
        val paid = d.bills.filter { it.paid && it.key !in hidden }
        item {
            TodayCard(tr("Bills to pay"), "file") {
                if (open.isEmpty()) Muted(tr("No bills to pay. 🎉"), Modifier.padding(6.dp))
                for (b in open) BillCard(b, now, ctx, nav,
                    onPaid = { dev.tern.beta.TernApp.instance.scope.launch { MailData.act(b.row, "label", null, target = PAID); load() } },
                    onHide = { hide(b.key) })
                if (paid.isNotEmpty()) Ghost(tn("{n} paid", "{n} paid", paid.size), if (showPaid) "chevron" else "right", color = tk.muted) { showPaid = !showPaid }
                if (showPaid) for (b in paid) Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { BillLine(b, now) { nav.openMail(b.row.account, b.row.summary.id, b.row.summary.threadId) } }
                    Ghost(tr("Not paid"), color = tk.muted) { dev.tern.beta.TernApp.instance.scope.launch { MailData.act(b.row, "unlabel", null, target = PAID); load() } }
                }
            }
        }
        val renewals = d.renewals.filter { it.key !in hidden }
        item {
            TodayCard(tr("Renewals"), "repeat") {
                if (renewals.isEmpty()) Muted(tr("No contracts or subscriptions renewing soon."), Modifier.padding(6.dp))
                for (r in renewals) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { nav.openMail(r.row.account, r.row.summary.id, r.row.summary.threadId) }.padding(6.dp)) {
                    val who = r.row.summary.from.firstOrNull()
                    Text(who?.display ?: r.row.summary.subject, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        (if (r.renewal.automatic) tr("Renews {date}", "date" to ymdLabel(r.renewal.date)) else tr("Ends {date}", "date" to ymdLabel(r.renewal.date))) +
                            (r.renewal.cancelBy?.let { " · " + tr("Cancel by {date}", "date" to ymdLabel(it)) } ?: ""),
                        color = tk.muted, fontSize = 13.sp,
                    )
                    Muted("“${r.renewal.phrase}”", maxLines = 2)
                    FlowRow(verticalArrangement = Arrangement.Center) {
                        SecondaryButton(tr("Add task"), "check") { addTask(r) }
                        Ghost(tr("Not a contract"), color = tk.muted) { hide(r.key) }
                    }
                }
            }
        }
    }
}

@Composable
private fun BillCard(b: BillItem, now: Long, ctx: Context, nav: Nav, onPaid: () -> Unit, onHide: () -> Unit) {
    val tk = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
        BillLine(b, now) { nav.openMail(b.row.account, b.row.summary.id, b.row.summary.threadId) }
        Column(Modifier.padding(start = 46.dp)) {
            Muted(b.row.summary.subject, maxLines = 1)
            b.bill.iban?.let { Text("IBAN $it", fontSize = 13.sp) }
            b.bill.reference?.let { Text(it, fontSize = 13.sp) }
            // BillsView's `.check` tag (the full sentence is its tooltip on the desktop).
            if (!b.bill.sure) Text(tr("check the invoice"), color = tk.amber, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
            FlowRow {
                b.bill.iban?.let { iban -> Ghost(tr("Copy IBAN"), "copy") { copy(ctx, iban.replace(" ", "")) } }
                b.bill.amount?.let { a -> Ghost(tr("Copy amount"), "copy") { copy(ctx, "%d.%02d".format(a / 100, a % 100)) } }
                b.bill.reference?.let { ref -> Ghost(tr("Copy reference"), "copy") { copy(ctx, ref) } }
                Ghost(tr("Paid"), "check", onClick = onPaid)
                Ghost(tr("Not a bill"), color = tk.muted, onClick = onHide)
            }
        }
    }
}
