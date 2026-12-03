package dev.tern.beta.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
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
