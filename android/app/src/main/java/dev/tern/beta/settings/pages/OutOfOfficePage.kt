package dev.tern.beta.settings.pages

import androidx.compose.runtime.Composable
import dev.tern.beta.ui.Nav

/** Settings › Out of office. */
@Composable
fun OutOfOfficePage(nav: Nav) {
    MailRules(RulesSection.VACATION)
}
