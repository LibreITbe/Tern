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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import dev.tern.beta.compose.ComposeScreen
import dev.tern.beta.compose.Drafts
import dev.tern.beta.settings.SettingsScreen
import dev.tern.beta.ui.*
import dev.tern.core.model.Address
import dev.tern.core.model.FullEmail
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Screens pushed over the modules (back closes them). */
sealed class Screen {
    data class Read(val row: Row, val mailbox: String?) : Screen()
    data class Compose(val account: String?, val replyTo: FullEmail?, val mode: String?, val draftId: String? = null) : Screen()
    data object AddAccount : Screen()
    data class Settings(val page: String? = null) : Screen()
    data object Search : Screen()
}

class MainActivity : androidx.fragment.app.FragmentActivity() {
    private var swipeX = 0f
    private var swipeY = 0f
    private var swipeArmed = false
    private var swipeDragging = false
    private var swipeVelocity: android.view.VelocityTracker? = null

    /**
     * A sideways drag over the reader, seen before the mail's WebView takes the touches. Once
     * the finger clearly moves sideways the children get a cancel and the drag goes to
     * `ReaderSwipe` live (the message follows the finger); a vertical move first leaves it alone.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val swipe = dev.tern.beta.ui.ReaderSwipe
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                swipeX = ev.rawX; swipeY = ev.rawY; swipeDragging = false
                // Not on a body that scrolls sideways: there the swipe scrolls the message.
                swipeArmed = swipe.listener != null && !dev.tern.beta.ui.ZoomWebView.scrollsSidewaysAt(ev.rawX, ev.rawY)
                swipeVelocity?.recycle()
                swipeVelocity = if (swipeArmed) android.view.VelocityTracker.obtain().also { it.addMovement(ev) } else null
            }
            android.view.MotionEvent.ACTION_MOVE -> if (swipeArmed) {
                swipeVelocity?.addMovement(ev)
                val dx = ev.rawX - swipeX
                val dy = ev.rawY - swipeY
                val l = swipe.listener
                if (l == null) swipeArmed = false
                else if (swipeDragging) { l.move(dx, ev.rawY); return true }
                else {
                    val slop = 14 * resources.displayMetrics.density
                    if (kotlin.math.abs(dy) > slop && kotlin.math.abs(dy) >= kotlin.math.abs(dx)) swipeArmed = false
                    else if (kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > 1.5f * kotlin.math.abs(dy)) {
                        swipeDragging = true
                        // The children (WebView, scrolling column) stop here.
                        val cancel = android.view.MotionEvent.obtain(ev).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        l.start(ev.rawY)
                        l.move(dx, ev.rawY)
                        return true
                    }
                }
            }
            android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                if (swipeDragging) { swipe.listener?.end(0f, 0f); swipeDragging = false; swipeArmed = false; return true }
                swipeArmed = false
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> if (swipeDragging) {
                swipeDragging = false; swipeArmed = false
                val v = swipeVelocity
                v?.addMovement(ev)
                v?.computeCurrentVelocity(1000)
                val vx = if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) v?.xVelocity ?: 0f else 0f
                swipe.listener?.end(if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) ev.rawX - swipeX else 0f, vx)
                return true
            }
        }
        if (swipeDragging) return true
        return super.dispatchTouchEvent(ev)
    }

    /** A message to open (notification tap), consumed by the UI. */
    private val opening = mutableStateOf<Triple<String, String, String>?>(null)

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        readOpen(intent)
    }

    /** A mailto: link or something shared from another app, consumed by the UI. */
    private val incoming = mutableStateOf<android.content.Intent?>(null)

    override fun onStop() {
        super.onStop()
        if (!AppLock.prompting) AppLock.awayAt = System.currentTimeMillis()
    }

    override fun onStart() {
        super.onStart()
        val s = dev.tern.beta.settings.Prefs.current
        // Screens stay out of the recents preview and screenshots while the lock is on.
        if (s.appLock) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        if (s.appLock && !AppLock.prompting && System.currentTimeMillis() - AppLock.awayAt >= s.lockAfter * 1000L) AppLock.locked.value = true
    }

    private fun readOpen(intent: android.content.Intent?) {
        if (dev.tern.beta.widget.Shortcuts.read(intent)) return
        // The meeting card: its meeting page (in Today).
        if (intent?.action == dev.tern.beta.today.MeetingCard.ACTION_OPEN) {
            val account = intent.getStringExtra(dev.tern.beta.today.MeetingCard.EXTRA_ACCOUNT) ?: return
            val event = intent.getStringExtra(dev.tern.beta.today.MeetingCard.EXTRA_EVENT) ?: return
            val start = intent.getLongExtra(dev.tern.beta.today.MeetingCard.EXTRA_START, 0)
            TernApp.instance.scope.launch {
                val occ = dev.tern.beta.today.MeetingCard.occurrence(account, event, start) ?: return@launch
                dev.tern.beta.today.MeetingHost.pending.value =
                    dev.tern.beta.today.MeetingHost.Pending(dev.tern.beta.today.MeetingRef(account, occ), null)
                dev.tern.beta.widget.Shortcuts.requested.value = Module.TODAY
            }
            return
        }
        when (intent?.action) {
            android.content.Intent.ACTION_SENDTO, android.content.Intent.ACTION_VIEW, android.content.Intent.ACTION_SEND, android.content.Intent.ACTION_SEND_MULTIPLE ->
                if (intent.data?.scheme == "mailto" || intent.action!!.startsWith("android.intent.action.SEND")) { incoming.value = intent; return }
        }
        val a = intent?.getStringExtra(dev.tern.beta.push.Notifier.EXTRA_ACCOUNT) ?: return
        val e = intent.getStringExtra(dev.tern.beta.push.Notifier.EXTRA_EMAIL) ?: return
        val t = intent.getStringExtra(dev.tern.beta.push.Notifier.EXTRA_THREAD) ?: return
        opening.value = Triple(a, e, t)
    }

    override fun onDestroy() {
        // Leaving Tern (not a rotation): let the renderer go.
        if (isFinishing) dev.tern.beta.ui.WebViewWarm.stop()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (dev.tern.beta.settings.Prefs.current.appLock) AppLock.locked.value = true
        dev.tern.beta.push.ConnectionService.setEnabled(this, dev.tern.beta.settings.Prefs.current.stayConnected)
        readOpen(intent)
        // Opening a message shouldn't wait for Chromium and a new renderer process.
        dev.tern.beta.ui.WebViewWarm.start(this)
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        val app = TernApp.instance
        setContent {
            TernTheme {
                // Status and navigation bar icons follow Tern's theme, not the phone's: left to the
                // system, some phones (Xiaomi, OPPO…) pick the icon colour from what's behind the bar
                // and flip it back and forth over the canvas's mid-tone gradient (seen as flicker).
                val darkLook = LocalTokens.current.dark
                LaunchedEffect(darkLook) {
                    val clear = android.graphics.Color.TRANSPARENT
                    val scrimLight = android.graphics.Color.argb(0xe6, 0xff, 0xff, 0xff)
                    val scrimDark = android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)
                    enableEdgeToEdge(
                        statusBarStyle = if (darkLook) androidx.activity.SystemBarStyle.dark(clear) else androidx.activity.SystemBarStyle.light(clear, clear),
                        navigationBarStyle = if (darkLook) androidx.activity.SystemBarStyle.dark(scrimDark) else androidx.activity.SystemBarStyle.light(scrimLight, scrimDark),
                    )
                }
                // The canvas behind everything: transparent bars (Glass, Aurora) show the look, not the window.
                Surface(Modifier.fillMaxSize().canvasBackground(), color = Color.Transparent, contentColor = LocalTokens.current.fg) {
                    val accounts by app.db.accounts().all().collectAsState(null)
                    val stack = remember { mutableStateListOf<Screen>() }
                    var module by remember { mutableStateOf(Module.MAIL) }
                    var place by remember { mutableStateOf<Place>(Place.Inboxes) }
                    // Where Back from a smart view (Orders, Bills, Newsletters…) returns to.
                    var placeBefore by remember { mutableStateOf<Place>(Place.Inboxes) }
                    /** The module a smart view was opened from (Today's cards open Bills, Orders…). */
                    var moduleBefore by remember { mutableStateOf<Module?>(null) }
                    val snack = remember { SnackbarHostState() }
                    val scope = rememberCoroutineScope()
                    val list = accounts ?: return@Surface
                    if (list.isEmpty()) { LoginScreen(onDone = {}); return@Surface }
                    // A folder or search of an account that was removed falls back to All inboxes
                    // (the list otherwise showed "Nothing here" without a title).
                    LaunchedEffect(list) {
                        val keys = list.map { it.key }.toSet()
                        fun gone(p: Place) = when (p) {
                            is Place.Folder -> p.account !in keys
                            is Place.Search -> p.account != null && p.account !in keys
                            else -> false
                        }
                        if (gone(place)) place = Place.Inboxes
                        if (gone(placeBefore)) placeBefore = Place.Inboxes
                    }

                    fun push(s: Screen) { stack.add(s) }
                    // Opening a message: one at a time (a second tap while the first is on its way
                    // is ignored), and the folder lookup never holds the reader back for long.
                    var openBusy by remember { mutableStateOf(false) }
                    fun openRow(r: Row, mailbox: (suspend () -> String?)? = null) {
                        if (openBusy) return
                        openBusy = true
                        scope.launch {
                            try {
                                val box = kotlinx.coroutines.withTimeoutOrNull(400) { (mailbox ?: { MailData.mailboxFor(r) })() }
                                    ?: r.summary.mailboxIds.firstOrNull()
                                push(Screen.Read(r, box))
                            } finally { openBusy = false }
                        }
                    }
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
                            override fun openPlace(p: Place) {
                                if (p is Place.Smart) { moduleBefore = module.takeIf { it != Module.MAIL }; if (place !is Place.Smart) placeBefore = place }
                                stack.clear(); module = Module.MAIL; place = p
                            }
                            override fun compose(account: String?, to: List<Address>, subject: String, body: String, attachBlobs: List<AttachBlob>) {
                                scope.launch {
                                    val e = Drafts.create(account, null, null, to, subject, body, attachBlobs)
                                    push(Screen.Compose(e.account, null, null, e.draft.id))
                                }
                            }
                            override fun openDraft(account: String, draftId: String) { push(Screen.Compose(account, null, null, draftId)) }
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

                    // The welcome tour: once per device when the main view shows with accounts
                    // (shortly, like App.svelte), and from Settings › Updates; it shows Mail.
                    LaunchedEffect(Unit) {
                        if (dev.tern.beta.settings.Prefs.current.tourSeen) return@LaunchedEffect
                        kotlinx.coroutines.delay(800)
                        if (!dev.tern.beta.settings.Prefs.current.tourSeen && stack.isEmpty()) Tour.start()
                    }
                    LaunchedEffect(Tour.open) { if (Tour.open) { stack.clear(); module = Module.MAIL } }

                    // A launcher shortcut (Today, Calendar) opens its module.
                    val wanted = dev.tern.beta.widget.Shortcuts.requested.value
                    LaunchedEffect(wanted) { wanted?.let { dev.tern.beta.widget.Shortcuts.requested.value = null; nav.module(it) } }
                    // The invoice collector filed something (Settings › Filters).
                    LaunchedEffect(Unit) { dev.tern.beta.settings.Invoices.filed.collect { n -> nav.toast(tn("{n} invoice filed.", "{n} invoices filed.", n)) } }

                    // A tapped notification opens its message.
                    val open = opening.value
                    LaunchedEffect(open) {
                        val (a, e, t) = open ?: return@LaunchedEffect
                        opening.value = null
                        nav.openMail(a, e, t)
                    }

                    // mailto: links and shares from other apps → a new message.
                    val inc = incoming.value
                    LaunchedEffect(inc) {
                        val i = inc ?: return@LaunchedEffect
                        // Clear it only when done: clearing first restarted this effect, which
                        // cancelled the work half-way ("The coroutine was canceled…" as a toast).
                        try {
                            openShared(i)?.let { e -> push(Screen.Compose(e.account, null, null, e.draft.id)) }
                        } catch (c: kotlinx.coroutines.CancellationException) {
                            throw c
                        } catch (t: Throwable) {
                            nav.toast(translateMessage(t.message ?: "error"))
                        }
                        if (incoming.value === i) incoming.value = null
                    }

                    // Undo for actions (archive, delete, move, snooze, spam, mute) and plain toasts.
                    MailToasts(snack)

                    // After sending (MailView `sentToast` / `mergeToast`): a countdown with Undo while
                    // the message is held, "Scheduled for …" with Undo, or a plain confirmation.
                    LaunchedEffect(Unit) {
                        androidx.compose.runtime.snapshotFlow { dev.tern.beta.compose.ComposeEvents.lastSent.value }.collect { m ->
                            if (m == null) return@collect
                            dev.tern.beta.compose.ComposeEvents.lastSent.value = null
                            scope.launch {
                                snack.currentSnackbarData?.dismiss()
                                val now = System.currentTimeMillis()
                                val left = m.sendAt?.let { it * 1000 - now } ?: 0L
                                val merge = m.merged.size
                                val r: SnackbarResult? = when {
                                    left <= 0 -> {
                                        snack.showSnackbar(if (merge > 0) tn("Sent to {n} person.", "Sent to {n} people.", merge) else tr("Message sent."),
                                            duration = SnackbarDuration.Short)
                                        null
                                    }
                                    left > 60_000 && merge == 0 -> withTimeoutOrNull(10_000) {
                                        snack.showSnackbar(tr("Scheduled for {when}.", "when" to whenText(m.sendAt!!)), actionLabel = tr("Undo"),
                                            duration = SnackbarDuration.Indefinite)
                                    }
                                    else -> {
                                        val label: (Int) -> String = if (merge > 0) { _ -> tn("Sending to {n} person…", "Sending to {n} people…", merge) }
                                            else { n -> tn("Sending in {n} second…", "Sending in {n} seconds…", n) }
                                        val res = withTimeoutOrNull(left + if (merge > 0) 1500 else 0) {
                                            snack.showSnackbar(CountdownVisuals(m.sendAt!!, label, tr("Undo")))
                                        }
                                        if (res == null && merge == 0) launch { snack.showSnackbar(tr("Message sent."), duration = SnackbarDuration.Short) }
                                        res
                                    }
                                }
                                if (r == SnackbarResult.ActionPerformed) {
                                    try {
                                        val e = Drafts.undo(m)
                                        dev.tern.beta.ui.TernFlight.back()
                                        push(Screen.Compose(e.account, null, null, e.draft.id))
                                    } catch (ex: Exception) {
                                        snack.showSnackbar(tr("Too late: the message was already sent."))
                                    }
                                }
                            }
                        }
                    }

                    CompositionLocalProvider(LocalNav provides nav) { Box(Modifier.fillMaxSize()) {
                        val top = stack.lastOrNull()
                        if (top == null) {
                            Column(Modifier.fillMaxSize()) {
                                Box(Modifier.weight(1f)) {
                                    when (module) {
                                        Module.MAIL -> {
                                        // Back from a folder or view returns to the inbox first; only from
                                        // there does it leave the app (the drawer's own Back comes first).
                                        BackHandler(enabled = place !is Place.Smart && place != Place.Inboxes) { place = Place.Inboxes }
                                        MailScreen(
                                            place = place,
                                            onPlace = { p -> if (place !is Place.Smart) placeBefore = place; moduleBefore = null; place = p },
                                            onOpen = { r ->
                                                val folder = place as? Place.Folder
                                                scope.launch {
                                                    val role = folder?.let { app.db.mail().mailbox(it.account, it.mailboxId)?.role }
                                                    if (role == "drafts") {
                                                        // A draft opens in the composer (it continues where it was left).
                                                        runCatching { Drafts.fromServer(r.account, r.summary.id) }
                                                            .onSuccess { e -> push(Screen.Compose(e.account, null, null, e.draft.id)) }
                                                            .onFailure { nav.toast(translateMessage(it.message ?: "error")) }
                                                    } else openRow(r) { folder?.mailboxId ?: MailData.mailboxFor(r) }
                                                }
                                            },
                                            onCompose = { push(Screen.Compose(null, null, null)) },
                                            onAddAccount = { push(Screen.AddAccount) },
                                            onSettings = { push(Screen.Settings()) },
                                            onSearch = { SearchMemory.clear(); push(Screen.Search) },
                                            smart = { sp ->
                                                // A smart view is a place inside Mail, not a screen on the stack:
                                                // its back arrow and the system Back return to the previous place.
                                                fun leave() { moduleBefore?.let { module = it }; moduleBefore = null; place = placeBefore }
                                                val inner = remember(sp.id) { object : Nav by nav { override fun back() = leave() } }
                                                BackHandler { leave() }
                                                dev.tern.beta.today.SmartViews.byKey(sp.id)?.content?.invoke(inner)
                                            },
                                            // Inside the mail screen, so its drawer covers the bar (as in the Tauri app).
                                            bottomBar = { ModuleBar(module) { if (it == null) push(Screen.Settings()) else module = it } },
                                        )
                                        }
                                        Module.TODAY -> Canvas(Modifier.fillMaxSize()) { dev.tern.beta.today.TodayModule(nav) }
                                        Module.CALENDAR -> Canvas(Modifier.fillMaxSize()) { dev.tern.beta.calendar.CalendarModule(nav) }
                                        Module.CONTACTS -> Canvas(Modifier.fillMaxSize()) { dev.tern.beta.contacts.ContactsModule(nav) }
                                        Module.FILES -> Canvas(Modifier.fillMaxSize()) { dev.tern.beta.files.FilesModule(nav) }
                                    }
                                }
                                if (module != Module.MAIL) ModuleBar(module) { if (it == null) push(Screen.Settings()) else module = it }
                            }
                        } else when (top) {
                            is Screen.Read -> key(top.row.key) { ReaderScreen(top.row, top.mailbox, onBack = ::pop, onReply = { e, mode -> push(Screen.Compose(top.row.account, e, mode)) },
                                bottomBar = { ModuleBar(Module.MAIL) { stack.clear(); if (it == null) push(Screen.Settings()) else module = it } },
                                nav = nav, onOpenDraft = { account, draftId -> push(Screen.Compose(account, null, null, draftId)) },
                                // Left = older, right = newer in the list the reader came from.
                                neighbour = { older ->
                                    val list = MailData.shown
                                    val i = list.indexOfFirst { it.key == top.row.key }
                                    if (i < 0) null else list.getOrNull(if (older) i + 1 else i - 1)
                                },
                                onSwipe = { next -> stack.removeAt(stack.lastIndex); push(Screen.Read(next, top.mailbox)) }) }
                            is Screen.Compose -> key(top) { ComposeScreen(top.account, top.replyTo, top.mode, top.draftId, onClose = ::pop) }
                            Screen.AddAccount -> LoginScreen(onDone = ::pop, onCancel = ::pop)
                            is Screen.Settings -> SettingsScreen(nav, top.page, onBack = ::pop, onAddAccount = { push(Screen.AddAccount) })
                            Screen.Search -> SearchScreen(onBack = ::pop, onOpen = { r -> openRow(r) })
                        }
                        // A newer beta (UpdateBanner.svelte): main screens only, above the bottom bar.
                        if (top == null) dev.tern.beta.settings.pages.UpdateBanner(
                            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(start = 12.dp, end = 12.dp, bottom = 72.dp))
                        if (top == null) WelcomeTourOverlay()
                        // Offline, on screens without the mail list's own banner.
                        OfflinePill(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 80.dp), nav = nav,
                            show = ((top == null && module != Module.MAIL) || top is Screen.Read) && snack.currentSnackbarData == null)
                        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 88.dp)) { TernSnackbar(it) }
                        dev.tern.beta.ui.TernFlightOverlay()
                        if (AppLock.locked.value) LockScreen { AppLock.unlock(this@MainActivity) }
                    } }
                }
            }
        }
    }
}

/** A new draft from a mailto: link or a share (port of take_android_share / from_shared). */
private suspend fun MainActivity.openShared(i: android.content.Intent): dev.tern.beta.compose.Editing? {
    val link = i.data?.takeIf { it.scheme == "mailto" }?.toString()
    val m = link?.let { dev.tern.core.mail.parseMailto(it) }
    val text = i.getStringExtra(android.content.Intent.EXTRA_TEXT).orEmpty()
    val subject = i.getStringExtra(android.content.Intent.EXTRA_SUBJECT).orEmpty()
    // Shared to a person in the share sheet (push/People.kt): they're the recipient.
    val person = dev.tern.beta.push.People.addressOf(i.getStringExtra(androidx.core.content.pm.ShortcutManagerCompat.EXTRA_SHORTCUT_ID))
    val to = (m?.to.orEmpty()) + i.getStringArrayExtra(android.content.Intent.EXTRA_EMAIL).orEmpty().map { Address(null, it) } +
        listOfNotNull(person?.let { Address(null, it) })
    val e = Drafts.create(null, null, null, to.distinctBy { it.email.lowercase() }, m?.subject?.ifBlank { null } ?: subject, m?.body?.ifBlank { null } ?: text)
    var draft = e.draft.copy(cc = m?.cc.orEmpty(), bcc = m?.bcc.orEmpty())
    // Shared files (content:// URIs, never our own).
    val uris = buildList {
        @Suppress("DEPRECATION")
        (i.getParcelableExtra<android.net.Uri>(android.content.Intent.EXTRA_STREAM))?.let { add(it) }
        @Suppress("DEPRECATION")
        i.getParcelableArrayListExtra<android.net.Uri>(android.content.Intent.EXTRA_STREAM)?.let { addAll(it) }
    }.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }
    for (u in uris.take(20)) {
        val (name, size) = contentResolver.query(u, null, null, null, null)?.use { c ->
            c.moveToFirst()
            c.getString(c.getColumnIndexOrThrow(android.provider.OpenableColumns.DISPLAY_NAME)) to c.getLong(c.getColumnIndexOrThrow(android.provider.OpenableColumns.SIZE))
        } ?: ("attachment" to 0L)
        if (size > 50_000_000) continue
        val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { contentResolver.openInputStream(u)?.use { it.readBytes() } } ?: continue
        draft = draft.copy(attachments = draft.attachments + Drafts.addAttachment(draft.id, name, contentResolver.getType(u) ?: "application/octet-stream", bytes))
    }
    val out = e.copy(draft = draft)
    Drafts.save(out)
    return out
}

/** The bottom bar (desktop phone layout): Today / Mail / Calendar / Contacts / Files / Settings (null). */
@Composable
private fun ModuleBar(current: Module, onPick: (Module?) -> Unit) {
    val tk = LocalTokens.current
    val items = listOf(
        Module.TODAY to "sparkle", Module.MAIL to "mail", Module.CALENDAR to "calendar",
        Module.CONTACTS to "contacts", Module.FILES to "cloud", null to "settings",
    )
    // App.svelte's rail as a bottom bar: --sidebar over the canvas (transparent in Glass and
    // Aurora, ink in Business), a hairline on top, the selected item as a filled tile.
    val barBg = when {
        tk.ink != null -> tk.ink
        Looks.style.value == Style.GLASS || Looks.style.value == Style.AURORA -> Color.Transparent
        Looks.style.value == Style.MINIMAL -> tk.surface
        tk.dark -> dev.tern.beta.ui.hex("#12141a")
        else -> dev.tern.beta.ui.hex("#eceef2")
    }
    Column(Modifier.tourTarget("modules").background(barBg)) {
        HorizontalDivider(color = if (tk.ink != null) Color.White.copy(alpha = 0.08f) else tk.border)
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 0.2.rem, vertical = 0.3.rem),
            horizontalArrangement = Arrangement.SpaceAround) {
            for ((m, icon) in items) {
                val on = m == current
                val fg = when {
                    tk.ink != null && on -> Color.White
                    tk.ink != null -> Color.White.copy(alpha = 0.62f)
                    on -> tk.navSelectedFg
                    else -> tk.muted
                }
                val selBg = when {
                    !on -> Color.Transparent
                    tk.ink != null -> Color.White.copy(alpha = 0.1f)
                    else -> tk.navSelectedBg
                }
                Column(
                    Modifier.weight(1f).widthIn(max = 5.5.rem).then(if (m == null) Modifier.tourTarget("settings") else Modifier)
                        .then(if (on && !tk.dark && tk.ink == null) Modifier.shadow(3.dp, RoundedCornerShape(tk.radius * 0.55f), clip = false, ambientColor = Color(0x22101828), spotColor = Color(0x22101828)) else Modifier)
                        .clip(RoundedCornerShape(tk.radius * 0.55f)).background(selBg)
                        .clickable { onPick(m) }.padding(start = 0.15.rem, end = 0.15.rem, top = 0.4.rem, bottom = 0.35.rem),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    TernIcon(icon, null, size = 20.dp, tint = fg)
                    Spacer(Modifier.height(0.15.rem))
                    Text(tr(m?.title ?: "Settings"), fontSize = 0.68.remSp, lineHeight = 0.9.remSp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        }
    }
}
