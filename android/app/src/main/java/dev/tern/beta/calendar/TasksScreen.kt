package dev.tern.beta.calendar

import android.app.DatePickerDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.*
import dev.tern.core.calendar.Task
import dev.tern.core.calendar.taskFromJson
import kotlinx.coroutines.launch
import java.time.LocalDate

private data class TaskRow(val account: String, val task: Task)

/** Tasks (JSCalendar Task objects in the calendars): add, complete, set a due date, delete. */
@Composable
internal fun TasksScreen(snap: CalSnapshot, nav: Nav, onBack: () -> Unit) {
    val tk = LocalTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rows = remember(snap) { snap.tasks.map { TaskRow(it.account, taskFromJson(it.json)) } }
    val open = rows.filter { !it.task.done }.sortedWith(compareBy({ it.task.due == null }, { it.task.due }, { it.task.title.lowercase() }))
    val done = rows.filter { it.task.done }
    var showDone by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var due by remember { mutableStateOf<LocalDate?>(null) }
    var busy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<TaskRow?>(null) }

    fun act(block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try { block() } catch (e: Exception) { nav.toast(translateMessage(e.message ?: e.javaClass.simpleName)) }
            busy = false
        }
    }
    fun add() {
        val title = text.trim()
        if (title.isEmpty()) return
        val cal = defaultCalendar(snap) ?: run { nav.toast(tr("No calendar to add events to.")); return }
        val d = due
        act {
            CalendarData.saveTask(cal.account, Task(calendarId = cal.cal.id, title = title, due = d?.atStartOfDay()?.format(LOCAL)))
            text = ""; due = null
        }
    }
    fun pickDue(start: LocalDate?, set: (LocalDate) -> Unit) {
        val d = start ?: LocalDate.now()
        DatePickerDialog(context, { _, y, m, day -> set(LocalDate.of(y, m + 1, day)) }, d.year, d.monthValue - 1, d.dayOfMonth).show()
    }

    Column(Modifier.fillMaxSize().background(tk.paneBg).statusBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 0.7.rem, end = 0.75.rem, top = 0.55.rem, bottom = 0.4.rem), verticalAlignment = Alignment.CenterVertically) {
            GhostIcon("left", tr("Back"), size = 20.dp, tint = tk.fg, onClick = onBack)
            Spacer(Modifier.width(0.3.rem))
            Text(tr("Tasks"), fontSize = tk.titleSize, fontWeight = FontWeight(750), letterSpacing = (tk.titleSize.value * -0.02f).sp,
                style = androidx.compose.ui.text.TextStyle(brush = if (Looks.style.value == Style.AURORA) auroraTitleBrush() else null))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Field(
                text, { text = it }, placeholder = { Text(tr("Add a task")) }, singleLine = true, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { add() }),
            )
            IconButton({ pickDue(due) { due = it } }) { TernIcon("calendar", tr("Due date (optional)"), tint = if (due != null) tk.accent else tk.muted) }
            Primary(tr("Add"), enabled = !busy && text.isNotBlank(), onClick = ::add)
        }
        due?.let { d ->
            Row(Modifier.padding(start = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Hint(dateLabel(d))
                IconButton({ due = null }, Modifier.size(28.dp)) { TernIcon("close", tr("Remove due date"), size = 12.dp) }
            }
        }
        LazyColumn(Modifier.weight(1f).padding(top = 8.dp)) {
            if (open.isEmpty()) item { Hint(tr("No open tasks."), Modifier.padding(16.dp)) }
            items(open, key = { it.account + it.task.id }) { r -> TaskLine(r, busy, ::act, { pickDue(r.task.due?.take(10)?.let(LocalDate::parse)) { d -> act { CalendarData.saveTask(r.account, r.task.copy(due = d.atStartOfDay().format(LOCAL))) } } }, { deleting = r }) }
            if (done.isNotEmpty()) {
                item {
                    TextButton({ showDone = !showDone }, Modifier.padding(horizontal = 8.dp)) { Text(tr("Completed ({n})", "n" to done.size)) }
                }
                if (showDone) items(done, key = { it.account + it.task.id }) { r -> TaskLine(r, busy, ::act, {}, { deleting = r }) }
            }
        }
    }
    deleting?.let { r ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(tr("Delete “{name}”?", "name" to r.task.title)) },
            confirmButton = { TextButton({ deleting = null; act { CalendarData.deleteTask(r.account, r.task.id) } }) { Text(tr("Delete"), color = tk.danger) } },
            dismissButton = { TextButton({ deleting = null }) { Text(tr("Cancel")) } },
        )
    }
}

@Composable
private fun TaskLine(r: TaskRow, busy: Boolean, act: (suspend () -> Unit) -> Unit, onDue: () -> Unit, onDelete: () -> Unit) {
    val tk = LocalTokens.current
    val t = r.task
    val dueDay = t.due?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    Row(Modifier.fillMaxWidth().clickable(enabled = !t.done, onClick = onDue).padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Check(t.done, { v -> if (!busy) act { CalendarData.saveTask(r.account, t.copy(done = v)) } })
        Column(Modifier.weight(1f)) {
            Text(t.title.ifBlank { tr("(no title)") }, textDecoration = if (t.done) TextDecoration.LineThrough else null, color = if (t.done) tk.muted else tk.fg)
            dueDay?.let { Text(dateLabel(it), fontSize = 12.sp, color = if (!t.done && it.isBefore(LocalDate.now())) tk.danger else tk.muted) }
        }
        IconButton(onDelete, Modifier.size(36.dp)) { TernIcon("trash", tr("Delete {title}", "title" to t.title), size = 16.dp, tint = tk.muted) }
    }
}
