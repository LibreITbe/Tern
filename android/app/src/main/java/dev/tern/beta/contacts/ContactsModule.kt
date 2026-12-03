package dev.tern.beta.contacts

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.tern.beta.ui.Nav
import dev.tern.beta.ui.tr

/** The Contacts module (entry point the app shell shows when "Contacts" is chosen in the bottom bar). */
@Composable
fun ContactsModule(nav: Nav) {
    Text(tr("Coming in the next beta."), Modifier.padding(24.dp))
}
