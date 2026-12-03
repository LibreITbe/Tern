package dev.tern.beta.settings.pages

import androidx.compose.runtime.Composable
import dev.tern.beta.ui.Nav

/** Settings › Filters, screener, blocked and trusted senders, masked addresses. */
@Composable
fun FiltersPage(nav: Nav) {
    MailRules(RulesSection.RULES)
}
