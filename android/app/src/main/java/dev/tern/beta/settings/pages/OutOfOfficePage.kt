package dev.tern.beta.settings.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.tern.beta.ui.Nav
import dev.tern.beta.ui.tr

/** Settings › Out of office. */
@Composable
fun OutOfOfficePage(nav: Nav) {
    Text(tr("Coming in the next beta."), Modifier.padding(16.dp))
}
