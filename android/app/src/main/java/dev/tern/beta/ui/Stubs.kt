package dev.tern.beta.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.tern.core.model.FullEmail

/** Screens still being ported. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Pending(title: String, onBack: () -> Unit) {
    Scaffold(topBar = { TopAppBar(title = { Text(title) }, navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) } }) }) { pad ->
        Text(tr("Coming in the next beta."), Modifier.padding(pad).padding(16.dp))
    }
}

@Composable fun ComposeScreen(account: String?, replyTo: FullEmail?, mode: String?, onClose: () -> Unit) = Pending(tr("New message"), onClose)
@Composable fun SettingsScreen(onBack: () -> Unit) = Pending(tr("Settings"), onBack)
@Composable fun SearchScreen(onBack: () -> Unit, onOpen: (Row) -> Unit) = Pending(tr("Search"), onBack)
