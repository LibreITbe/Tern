package dev.tern.beta.contacts

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tern.beta.ui.*
import dev.tern.core.contact.Contact
import dev.tern.core.contact.ContactEntry
import dev.tern.core.contact.Label
import dev.tern.core.contact.parseBirthday
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** New or edited contact (ContactsView's `.editor`). Saved locally; the session pushes it. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ContactEditor(state: ContactsState, account: String, initial: Contact, isNew: Boolean, onCancel: () -> Unit, onSaved: (String, Contact) -> Unit) {
    val tk = LocalTokens.current
    val context = LocalContext.current
    val co = rememberCoroutineScope()
    var acc by remember { mutableStateOf(account) }
    var d by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var datePicker by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) co.launch {
            val url = ContactsData.photoFromUri(context, uri)
            if (url == null) error = tr("That picture can't be used.") else d = d.copy(newPhoto = url)
        }
    }
    val hasPhoto = d.newPhoto?.isNotEmpty() == true || (d.newPhoto == null && d.photo != null)
    val books = state.books[acc].orEmpty().filter { it.mayWrite }

    fun save() {
        val c = d.cleaned()
        if (c.displayName.isBlank()) { error = tr("Give the contact a name or an email address."); return }
        saving = true
        co.launch {
            try {
                val saved = ContactsData.save(acc, d)
                onSaved(acc, saved)
            } catch (e: Exception) {
                error = translateMessage(e.message ?: "")
                saving = false
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        BackToList(onCancel, if (isNew) tr("Back to the list") else tr("Back"))
        LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 32.dp)) {
            item {
                CardBox {
                    Text(if (isNew) tr("New contact") else tr("Edit contact"), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ContactAvatar(acc, d.copy(displayName = "${d.given} ${d.surname}".trim().ifBlank { d.displayName }), 72)
                        Spacer(Modifier.width(14.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            TButton(tr("Choose photo…"), { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, Btn.SECONDARY, small = true)
                            if (hasPhoto) TButton(tr("Remove photo"), { d = d.copy(newPhoto = "") }, Btn.GHOST, small = true)
                        }
                    }
                    if (isNew && state.several) {
                        Spacer(Modifier.height(12.dp))
                        Labeled(tr("Account")) {
                            Select(acc, state.contactAccounts.map { it.key to state.label(it.key) }, { acc = it; d = d.copy(addressBookIds = emptyList()) })
                        }
                    }
                    if (isNew && books.size > 1) {
                        Spacer(Modifier.height(12.dp))
                        Labeled(tr("Address book")) {
                            Select(d.addressBookIds.firstOrNull() ?: "", listOf("" to tr("Default")) + books.map { it.id to bookName(it) },
                                { d = d.copy(addressBookIds = if (it.isEmpty()) emptyList() else listOf(it)) })
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Field(tr("First name"), d.given, { d = d.copy(given = it) })
                    Spacer(Modifier.height(10.dp))
                    Field(tr("Last name"), d.surname, { d = d.copy(surname = it) })
                    Spacer(Modifier.height(10.dp))
                    Field(tr("Job title"), d.title, { d = d.copy(title = it) })
                    Spacer(Modifier.height(10.dp))
                    Field(tr("Organization"), d.organization, { d = d.copy(organization = it) })

                    Section(tr("Email")) {
                        d.emails.forEachIndexed { i, e ->
                            EntryRow(e, EMAIL_LABELS, "name@example.com", KeyboardType.Email, tr("Remove address"),
                                onChange = { n -> d = d.copy(emails = d.emails.toMutableList().also { it[i] = n }) },
                                onRemove = { d = d.copy(emails = d.emails.toMutableList().also { it.removeAt(i) }) })
                        }
                        TButton(tr("Add email"), { d = d.copy(emails = d.emails + ContactEntry(value = "", label = Label.OTHER)) }, Btn.GHOST, icon = "plus", small = true)
                    }
                    Section(tr("Phone")) {
                        d.phones.forEachIndexed { i, e ->
                            EntryRow(e, PHONE_LABELS, "+31 6 1234 5678", KeyboardType.Phone, tr("Remove number"),
                                onChange = { n -> d = d.copy(phones = d.phones.toMutableList().also { it[i] = n }) },
                                onRemove = { d = d.copy(phones = d.phones.toMutableList().also { it.removeAt(i) }) })
                        }
                        TButton(tr("Add phone"), { d = d.copy(phones = d.phones + ContactEntry(value = "", label = Label.MOBILE)) }, Btn.GHOST, icon = "plus", small = true)
                    }
                    Section(tr("Birthday")) {
                        val b = parseBirthday(d.birthday)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                            TButton(birthdayText(d.birthday) ?: tr("Choose a date…"), { datePicker = true }, Btn.SECONDARY, icon = "calendar")
                            if (b != null) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable {
                                    d = d.copy(birthday = if (b.year == null) "2000-${d.birthday.takeLast(5)}" else "--${d.birthday.takeLast(5)}")
                                }) {
                                    Checkbox(b.year == null, null)
                                    Spacer(Modifier.width(4.dp))
                                    Text(tr("Year unknown"))
                                }
                                TButton(tr("Remove"), { d = d.copy(birthday = "") }, Btn.GHOST, small = true)
                            }
                        }
                    }
                    Section(tr("Note")) {
                        Input(d.note, { d = d.copy(note = it) }, singleLine = false, minLines = 3)
                    }
                    error?.let { Text(it, color = tk.danger, modifier = Modifier.padding(top = 12.dp)) }
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TButton(if (saving) tr("Saving…") else tr("Save"), ::save, enabled = !saving)
                        TButton(tr("Cancel"), onCancel, Btn.SECONDARY)
                    }
                }
            }
        }
    }

    if (datePicker) {
        val b = parseBirthday(d.birthday)
        val start = b?.let { LocalDate.of(it.year ?: 2000, it.month, it.day) } ?: LocalDate.of(1990, 1, 1)
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { datePicker = false },
            confirmButton = {
                TextButton({
                    pickerState.selectedDateMillis?.let { ms ->
                        val day = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                        val md = "%02d-%02d".format(day.monthValue, day.dayOfMonth)
                        d = d.copy(birthday = if (b != null && b.year == null) "--$md" else "%04d-$md".format(day.year))
                    }
                    datePicker = false
                }) { Text(tr("OK")) }
            },
            dismissButton = { TextButton({ datePicker = false }) { Text(tr("Cancel")) } },
        ) { DatePicker(pickerState) }
    }
}

@Composable
private fun Labeled(label: String, content: @Composable () -> Unit) {
    val tk = LocalTokens.current
    Column {
        Text(label, color = tk.muted, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        content()
    }
}

@Composable
private fun EntryRow(
    e: ContactEntry, labels: List<Pair<Label, String>>, placeholder: String, keyboard: KeyboardType, removeLabel: String,
    onChange: (ContactEntry) -> Unit, onRemove: () -> Unit,
) {
    val tk = LocalTokens.current
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Select(e.label, labels.map { it.first to tr(it.second) }, { onChange(e.copy(label = it)) }, Modifier.width(104.dp))
        Spacer(Modifier.width(8.dp))
        Input(e.value, { onChange(e.copy(value = it)) }, Modifier.weight(1f), placeholder = placeholder, keyboard = keyboard)
        IconButton(onRemove) { TernIcon("close", removeLabel, size = 15.dp, tint = tk.muted) }
    }
}

/** "New group": a name (and the account), created locally. */
@Composable
internal fun NewGroupEditor(state: ContactsState, onCancel: () -> Unit, onCreated: (String, Contact) -> Unit) {
    val tk = LocalTokens.current
    val co = rememberCoroutineScope()
    var acc by remember { mutableStateOf(state.contactAccounts.firstOrNull()?.key ?: "") }
    var name by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        BackToList(onCancel)
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            CardBox {
                Text(tr("New group"), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                if (state.several) {
                    Spacer(Modifier.height(12.dp))
                    Labeled(tr("Account")) { Select(acc, state.contactAccounts.map { it.key to state.label(it.key) }, { acc = it }) }
                }
                Spacer(Modifier.height(12.dp))
                Field(tr("Group name"), name, { name = it })
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TButton(tr("Create group"), {
                        co.launch {
                            val g = ContactsData.save(acc, Contact(isGroup = true, displayName = name.trim()))
                            onCreated(acc, g)
                        }
                    }, enabled = name.isNotBlank() && acc.isNotEmpty())
                    TButton(tr("Cancel"), onCancel, Btn.SECONDARY)
                }
                if (acc.isEmpty()) Text(tr("None of your accounts' servers offer contacts."), color = tk.muted, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}
