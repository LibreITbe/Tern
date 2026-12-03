package dev.tern.beta.settings.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.tern.beta.ui.Nav
import dev.tern.beta.ui.tr

/** Settings › Notifications, push relay, do not disturb, VIPs. */
@Composable
fun NotificationsPage(nav: Nav) {
    Text(tr("Coming in the next beta."), Modifier.padding(16.dp))
}
