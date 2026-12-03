package dev.tern.beta

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import dev.tern.beta.ui.*
import dev.tern.core.model.FullEmail

/** The app's screens as a back stack (no navigation library needed). */
sealed class Screen {
    data object Mail : Screen()
    data class Read(val row: Row, val mailbox: String?) : Screen()
    data class Compose(val account: String?, val replyTo: FullEmail?, val mode: String?) : Screen()
    data object AddAccount : Screen()
    data object Settings : Screen()
    data object Search : Screen()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = TernApp.instance
        setContent {
            TernTheme {
                Surface {
                    val accounts by app.db.accounts().all().collectAsState(null)
                    val stack = remember { mutableStateListOf<Screen>(Screen.Mail) }
                    var place by remember { mutableStateOf<Place?>(null) }
                    val list = accounts ?: return@Surface
                    if (list.isEmpty()) {
                        LoginScreen(onDone = {})
                        return@Surface
                    }
                    if (place == null) place = Place.Inboxes
                    fun push(s: Screen) { stack.add(s) }
                    fun pop() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
                    BackHandler(stack.size > 1) { pop() }
                    when (val s = stack.last()) {
                        Screen.Mail -> MailScreen(
                            place = place!!,
                            onPlace = { place = it },
                            onOpen = { r ->
                                val p = place
                                val mb = (p as? Place.Folder)?.mailboxId
                                push(Screen.Read(r, mb))
                            },
                            onCompose = { push(Screen.Compose(null, null, null)) },
                            onAddAccount = { push(Screen.AddAccount) },
                            onSettings = { push(Screen.Settings) },
                            onSearch = { push(Screen.Search) },
                        )
                        is Screen.Read -> ReaderScreen(s.row, s.mailbox, onBack = ::pop, onReply = { e, mode -> push(Screen.Compose(s.row.account, e, mode)) })
                        is Screen.Compose -> ComposeScreen(s.account, s.replyTo, s.mode, onClose = ::pop)
                        Screen.AddAccount -> LoginScreen(onDone = ::pop, onCancel = ::pop)
                        Screen.Settings -> SettingsScreen(onBack = ::pop)
                        Screen.Search -> SearchScreen(onBack = ::pop, onOpen = { r -> push(Screen.Read(r, null)) })
                    }
                }
            }
        }
    }
}
