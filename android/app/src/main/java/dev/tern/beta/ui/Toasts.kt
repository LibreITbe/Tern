package dev.tern.beta.ui

import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The mail actions' toasts (MailView `offerUndo` / `showToast`): an undoable action shows its
 * message with Undo for 6 seconds; a newer toast replaces the one showing.
 */
@Composable
fun MailToasts(snack: SnackbarHostState) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(snack) {
        merge(MailData.undoOffers.map { it as Any }, MailData.notices).collectLatest { m ->
            snack.currentSnackbarData?.dismiss()
            when (m) {
                is UndoOffer -> {
                    val r = withTimeoutOrNull(6_000) {
                        snack.showSnackbar(m.message, actionLabel = tr("Undo"), duration = SnackbarDuration.Indefinite)
                    }
                    if (r == SnackbarResult.ActionPerformed) dev.tern.beta.TernApp.instance.scope.launch { MailData.undo(m) }
                }
                is String -> snack.showSnackbar(m, duration = SnackbarDuration.Short)
            }
        }
    }
}

/**
 * A toast whose text counts down to [until] (unix seconds): MailView's "Sending in {n}
 * seconds…" with Undo. Drawn by [TernSnackbar].
 */
class CountdownVisuals(
    val until: Long,
    val label: (Int) -> String,
    override val actionLabel: String?,
) : SnackbarVisuals {
    override val message: String get() = label(secondsLeft())
    override val withDismissAction = false
    override val duration = SnackbarDuration.Indefinite
    fun secondsLeft() = maxOf(1, Math.ceil((until * 1000 - System.currentTimeMillis()) / 1000.0).toInt())
}

/** The app's snackbar: the default one, with a live text for [CountdownVisuals]. */
@Composable
fun TernSnackbar(data: SnackbarData) {
    val v = data.visuals
    if (v !is CountdownVisuals) { Snackbar(data); return }
    var text by remember(v) { mutableStateOf(v.message) }
    LaunchedEffect(v) {
        while (true) { text = v.message; delay(250) }
    }
    Snackbar(action = v.actionLabel?.let { label -> { TextButton({ data.performAction() }) { Text(label) } } }) { Text(text) }
}
