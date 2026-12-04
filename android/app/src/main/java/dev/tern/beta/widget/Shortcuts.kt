package dev.tern.beta.widget

import android.content.Intent
import androidx.compose.runtime.mutableStateOf
import dev.tern.beta.ui.Module

/**
 * Launcher shortcuts (res/xml/shortcuts.xml): "New message" is a `mailto:` link (handled like
 * any mail link); Today and Calendar send action [ACTION_OPEN] with the module's name, which
 * MainActivity hands to [read] and the UI takes from [requested].
 */
object Shortcuts {
    const val ACTION_OPEN = "be.libreit.tern.OPEN"

    /** A module asked for by a shortcut, consumed by the UI. */
    val requested = mutableStateOf<Module?>(null)

    /** True when [intent] was a module shortcut (then nothing else reads it). */
    fun read(intent: Intent?): Boolean {
        if (intent?.action != ACTION_OPEN) return false
        requested.value = when (intent.getStringExtra("module")) {
            "today" -> Module.TODAY
            "calendar" -> Module.CALENDAR
            "contacts" -> Module.CONTACTS
            "files" -> Module.FILES
            else -> Module.MAIL
        }
        return true
    }
}
