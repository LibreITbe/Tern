package dev.tern.beta

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.tern.beta.compose.ComposeScreen
import dev.tern.beta.compose.Drafts
import dev.tern.beta.settings.SettingsScreen
import dev.tern.beta.ui.*
import dev.tern.core.model.Address
import dev.tern.core.model.FullEmail
import kotlinx.coroutines.launch

/** Screens pushed over the modules (back closes them). */
sealed class Screen {
    data class Read(val row: Row, val mailbox: String?) : Screen()
    data class Compose(val account: String?, val replyTo: FullEmail?, val mode: String?, val draftId: String? = null) : Screen()
    data object AddAccount : Screen()
    data class Settings(val page: String? = null) : Screen()
    data object Search : Screen()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = TernApp.instance
        setContent {
            TernTheme {
                Surface(color = Color.Transparent) {
                    val accounts by app.db.accounts().all().collectAsState(null)
                    val stack = remember { mutableStateListOf<Screen>() }
                    var module by remember { mutableStateOf(Module.MAIL) }
                    var place by remember { mutableStateOf<Place>(Place.Inboxes) }
                    val snack = remember { SnackbarHostState() }
                    val scope = rememberCoroutineScope()
                    val list = accounts ?: return@Surface
                    if (list.isEmpty()) { LoginScreen(onDone = {}); return@Surface }

                    fun push(s: Screen) { stack.add(s) }
                    fun pop() { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) }
                    BackHandler(stack.isNotEmpty() || module != Module.MAIL) { if (stack.isNotEmpty()) pop() else module = Module.MAIL }

                    val nav = remember {
                        object : Nav {
                            override fun module(m: Module) { stack.clear(); module = m }
                            override fun openMail(account: String, emailId: String, threadId: String) {
                                scope.launch {
                                    val row = app.db.mail().email(account, emailId)?.let { Row(account, app.accounts.store.summaryOf(it)) }
                                        ?: Row(account, dev.tern.core.model.EmailSummary(id = emailId, threadId = threadId))
                                    module = Module.MAIL
                                    push(Screen.Read(row, null))
                                }
                            }
                            override fun openPlace(p: Place) { stack.clear(); module = Module.MAIL; place = p }
                            override fun compose(account: String?, to: List<Address>, subject: String, body: String, attachBlobs: List<AttachBlob>) {
                                scope.launch {
                                    val e = Drafts.create(account, null, null, to, subject, body, attachBlobs)
                                    push(Screen.Compose(e.account, null, null, e.draft.id))
                                }
                            }
                            override fun openSettings(page: String?) { push(Screen.Settings(page)) }
                            override fun back() = pop()
                            override fun toast(text: String, actionLabel: String?, action: (() -> Unit)?) {
                                scope.launch {
                                    val r = snack.showSnackbar(text, actionLabel = actionLabel, duration = SnackbarDuration.Short)
                                    if (r == SnackbarResult.ActionPerformed) action?.invoke()
                                }
                            }
                        }
                    }

                    // Undo after sending.
                    val sent = dev.tern.beta.compose.ComposeEvents.lastSent.value
                    LaunchedEffect(sent) {
                        val m = sent ?: return@LaunchedEffect
                        dev.tern.beta.compose.ComposeEvents.lastSent.value = null
                        val r = snack.showSnackbar(tr("Message sent."), actionLabel = tr("Undo"), duration = SnackbarDuration.Short)
                        if (r == SnackbarResult.ActionPerformed) {
                            try {
                                val e = Drafts.undo(m)
                                push(Screen.Compose(e.account, null, null, e.draft.id))
                            } catch (ex: Exception) {
                                snack.showSnackbar(tr("Too late: the message was already sent."))
                            }
                        }
                    }

                    Box(Modifier.fillMaxSize()) {
                        val top = stack.lastOrNull()
                        if (top == null) {
                            Column(Modifier.fillMaxSize()) {
                                Box(Modifier.weight(1f)) {
                                    when (module) {
                                        Module.MAIL -> MailScreen(
                                            place = place,
                                            onPlace = { place = it },
                                            onOpen = { r -> push(Screen.Read(r, (place as? Place.Folder)?.mailboxId)) },
                                            onCompose = { push(Screen.Compose(null, null, null)) },
                                            onAddAccount = { push(Screen.AddAccount) },
                                            onSettings = { push(Screen.Settings()) },
                                            onSearch = { push(Screen.Search) },
                                        )
                                        Module.TODAY -> Canvas(Modifier.fillMaxSize()) { dev.tern.beta.today.TodayModule(nav) }
                                        Module.CALENDAR -> Canvas(Modifier.fillMaxSize()) { dev.tern.beta.calendar.CalendarModule(nav) }
                                        Module.CONTACTS -> Canvas(Modifier.fillMaxSize()) { dev.tern.beta.contacts.ContactsModule(nav) }
                                        Module.FILES -> Canvas(Modifier.fillMaxSize()) { dev.tern.beta.files.FilesModule(nav) }
                                    }
                                }
                                ModuleBar(module) { if (it == null) push(Screen.Settings()) else module = it }
                            }
                        } else when (top) {
                            is Screen.Read -> ReaderScreen(top.row, top.mailbox, onBack = ::pop, onReply = { e, mode -> push(Screen.Compose(top.row.account, e, mode)) })
                            is Screen.Compose -> key(top) { ComposeScreen(top.account, top.replyTo, top.mode, top.draftId, onClose = ::pop) }
                            Screen.AddAccount -> LoginScreen(onDone = ::pop, onCancel = ::pop)
                            is Screen.Settings -> SettingsScreen(nav, top.page, onBack = ::pop, onAddAccount = { push(Screen.AddAccount) })
                            Screen.Search -> SearchScreen(onBack = ::pop, onOpen = { r -> push(Screen.Read(r, null)) })
                        }
                        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 88.dp))
                    }
                }
            }
        }
    }
}

/** The bottom bar: Today / Mail / Calendar / Contacts / Files / Settings (null). */
@Composable
private fun ModuleBar(current: Module, onPick: (Module?) -> Unit) {
    val tk = LocalTokens.current
    NavigationBar(containerColor = tk.ink ?: tk.paneBg) {
        val items = listOf(
            Module.TODAY to Icons.Outlined.WbSunny, Module.MAIL to Icons.Outlined.Mail, Module.CALENDAR to Icons.Outlined.CalendarMonth,
            Module.CONTACTS to Icons.Outlined.Contacts, Module.FILES to Icons.Outlined.Folder,
        )
        for ((m, icon) in items) {
            NavigationBarItem(selected = current == m, onClick = { onPick(m) }, icon = { Icon(icon, null) }, label = { Text(tr(m.title)) })
        }
        NavigationBarItem(selected = false, onClick = { onPick(null) }, icon = { Icon(Icons.Outlined.Settings, null) }, label = { Text(tr("Settings")) })
    }
}
