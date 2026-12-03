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

    DetailPane {
        BackToList(onCancel, if (isNew) tr("Back to the list") else tr("Back"))
        LazyColumn(Modifier.fillMaxSize().imePadding()) {
            item {
                // `.editor`: a card whose parts sit 0.9rem apart.
                CardBox {
                    Column(verticalArrangement = Arrangement.spacedBy(0.9.rem)) {
                        // `.edit-head`: avatar 72, photo buttons beside it.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ContactAvatar(acc, d.copy(displayName = "${d.given} ${d.surname}".trim().ifBlank { d.displayName }), 72)
                            Spacer(Modifier.width(1.rem))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(0.4.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem)) {
                                TButton(tr("Choose photo…"), { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, Btn.SECONDARY, small = true)
                                if (hasPhoto) TButton(tr("Remove photo"), { d = d.copy(newPhoto = "") }, Btn.GHOST, small = true)
                            }
                        }
                        if (isNew && state.several) {
                            RowField(tr("Account")) {
                                Select(acc, state.contactAccounts.map { it.key to state.label(it.key) }, { acc = it; d = d.copy(addressBookIds = emptyList()) })
                            }
                        }
                        if (isNew && books.size > 1) {
                            RowField(tr("Address book")) {
                                Select(d.addressBookIds.firstOrNull() ?: "", listOf("" to tr("Default")) + books.map { it.id to bookName(it) },
                                    { d = d.copy(addressBookIds = if (it.isEmpty()) emptyList() else listOf(it)) })
                            }
                        }
                        // `.two`: two fields side by side, 0.8rem apart.
                        Row {
                            Field(tr("First name"), d.given, { d = d.copy(given = it) }, Modifier.weight(1f))
                            Spacer(Modifier.width(0.8.rem))
                            Field(tr("Last name"), d.surname, { d = d.copy(surname = it) }, Modifier.weight(1f))
                        }
                        Row {
                            Field(tr("Job title"), d.title, { d = d.copy(title = it) }, Modifier.weight(1f))
                            Spacer(Modifier.width(0.8.rem))
                            Field(tr("Organization"), d.organization, { d = d.copy(organization = it) }, Modifier.weight(1f))
                        }

                        Fieldset(tr("Email")) {
                            d.emails.forEachIndexed { i, e ->
                                EntryRow(e, EMAIL_LABELS, "name@example.com", KeyboardType.Email, tr("Remove address"),
                                    onChange = { n -> d = d.copy(emails = d.emails.toMutableList().also { it[i] = n }) },
                                    onRemove = { d = d.copy(emails = d.emails.toMutableList().also { it.removeAt(i) }) })
                            }
                            TButton(tr("Add email"), { d = d.copy(emails = d.emails + ContactEntry(value = "", label = Label.OTHER)) }, Btn.GHOST, icon = "plus", small = true)
                        }
                        Fieldset(tr("Phone")) {
                            d.phones.forEachIndexed { i, e ->
                                EntryRow(e, PHONE_LABELS, "+31 6 1234 5678", KeyboardType.Phone, tr("Remove number"),
                                    onChange = { n -> d = d.copy(phones = d.phones.toMutableList().also { it[i] = n }) },
                                    onRemove = { d = d.copy(phones = d.phones.toMutableList().also { it.removeAt(i) }) })
                            }
                            TButton(tr("Add phone"), { d = d.copy(phones = d.phones + ContactEntry(value = "", label = Label.MOBILE)) }, Btn.GHOST, icon = "plus", small = true)
                        }
                        // `.birthday`: the date field, then "Year unknown" and Remove beside it.
                        val b = parseBirthday(d.birthday)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(0.8.rem), verticalArrangement = Arrangement.spacedBy(0.4.rem), itemVerticalAlignment = Alignment.Bottom) {
                            Column {
                                FieldLabel(tr("Birthday"))
                                Spacer(Modifier.height(0.3.rem))
                                InputBox(birthdayText(d.birthday) ?: tr("Choose a date…"), b == null, { datePicker = true }, Modifier.widthIn(min = 10.rem), icon = "calendar")
                            }
                            if (b != null) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 0.45.rem).clickable {
                                    d = d.copy(birthday = if (b.year == null) "2000-${d.birthday.takeLast(5)}" else "--${d.birthday.takeLast(5)}")
                                }) {
                                    Checkbox(b.year == null, null, Modifier.size(18.dp), colors = CheckboxDefaults.colors(checkedColor = tk.accent, uncheckedColor = tk.muted))
                                    Spacer(Modifier.width(0.35.rem))
                                    Text(tr("Year unknown"))
                                }
                                TButton(tr("Remove"), { d = d.copy(birthday = "") }, Btn.GHOST, small = true, modifier = Modifier.padding(bottom = 0.2.rem))
                            }
                        }
                        Field(tr("Note"), d.note, { d = d.copy(note = it) }, singleLine = false, minLines = 3)
                        error?.let { Text(it, color = tk.danger) }
                        Row(horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                            TButton(if (saving) tr("Saving…") else tr("Save"), ::save, enabled = !saving)
                            TButton(tr("Cancel"), onCancel, Btn.SECONDARY)
                        }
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

/** `.row-field`: a 7rem label column beside the control. */
@Composable
private fun RowField(label: String, content: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        FieldLabel(label, Modifier.width(7.rem))
        Spacer(Modifier.width(0.6.rem))
        Box(Modifier.weight(1f, fill = false)) { content() }
    }
}

/** `fieldset`: the legend (0.3rem below), entries 0.45rem apart, then the add button. */
@Composable
private fun Fieldset(legend: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(0.45.rem)) {
        FieldLabel(legend, Modifier.padding(bottom = 0.3.rem))
        content()
    }
}

/** `.entry`: the kind (7rem select), the value, a ghost ×; 0.5rem apart. */
@Composable
private fun EntryRow(
    e: ContactEntry, labels: List<Pair<Label, String>>, placeholder: String, keyboard: KeyboardType, removeLabel: String,
    onChange: (ContactEntry) -> Unit, onRemove: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Select(e.label, labels.map { it.first to tr(it.second) }, { onChange(e.copy(label = it)) }, Modifier.width(7.rem))
        Spacer(Modifier.width(0.5.rem))
        Input(e.value, { onChange(e.copy(value = it)) }, Modifier.weight(1f), placeholder = placeholder, keyboard = keyboard)
        Spacer(Modifier.width(0.5.rem))
        TButton("", onRemove, Btn.GHOST, icon = "close", iconSize = 15.dp, contentDescription = removeLabel)
    }
}

/** "New group": a name (and the account), created locally. */
@Composable
internal fun NewGroupEditor(state: ContactsState, onCancel: () -> Unit, onCreated: (String, Contact) -> Unit) {
    val tk = LocalTokens.current
    val co = rememberCoroutineScope()
    var acc by remember { mutableStateOf(state.contactAccounts.firstOrNull()?.key ?: "") }
    var name by remember { mutableStateOf("") }
    DetailPane {
        BackToList(onCancel)
        CardBox {
            Column(verticalArrangement = Arrangement.spacedBy(0.9.rem)) {
                // `.form-title`: 1.3rem.
                Text(tr("New group"), fontSize = 1.3.remSp, lineHeight = 1.7.remSp, fontWeight = FontWeight.Bold)
                if (state.several) {
                    RowField(tr("Account")) { Select(acc, state.contactAccounts.map { it.key to state.label(it.key) }, { acc = it }) }
                }
                Field(tr("Group name"), name, { name = it })
                Row(horizontalArrangement = Arrangement.spacedBy(0.5.rem)) {
                    TButton(tr("Create group"), {
                        co.launch {
                            val g = ContactsData.save(acc, Contact(isGroup = true, displayName = name.trim()))
                            onCreated(acc, g)
                        }
                    }, enabled = name.isNotBlank() && acc.isNotEmpty())
                    TButton(tr("Cancel"), onCancel, Btn.SECONDARY)
                }
                if (acc.isEmpty()) Text(tr("None of your accounts' servers offer contacts."), color = tk.muted)
            }
        }
    }
}
