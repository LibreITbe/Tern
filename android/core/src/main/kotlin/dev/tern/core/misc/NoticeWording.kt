package dev.tern.core.misc

import dev.tern.core.jmap.Actor
import dev.tern.core.jmap.EventChange
import dev.tern.core.jmap.EventNotice
import dev.tern.core.jmap.ShareNotice

/*
 * Port of the wording in `src-tauri/src/notices.rs`: "someone shared something with you"
 * and "someone changed an event in your calendar" as notification title + body, worded
 * per language ("en" / "nl"), like the desktop's reminder notifications.
 */

/** Who did it: a name, else an address; Stalwart's admin (shares on a user's behalf) is nobody. */
private fun who(by: Actor): String = when {
    by.name.isNotEmpty() && !by.name.contains("admin") -> by.name
    by.email.isNotEmpty() && by.email.contains('@') -> by.email
    else -> ""
}

/**
 * Title and body of a share notification (null: nothing worth saying). [owner]: the name
 * of the account the object belongs to, when known.
 */
fun shareWording(n: ShareNotice, owner: String?, lang: String): Pair<String, String>? {
    if (n.couldRead == n.canRead) return null // rights changed, but not whether it can be seen
    val nl = lang == "nl"
    val kind = when (n.objectType) {
        "Mailbox" -> if (nl) "een mailmap" else "a mail folder"
        "Calendar" -> if (nl) "een agenda" else "a calendar"
        "AddressBook" -> if (nl) "een adresboek" else "an address book"
        "FileNode" -> if (nl) "een map in Bestanden" else "a folder in Files"
        else -> if (nl) "iets" else "something"
    }
    val what = if (n.name.isEmpty()) kind else "“${n.name}”"
    val by = who(n.by).ifEmpty { owner.orEmpty() }
    val title = when {
        nl && n.canRead -> "Met je gedeeld"
        nl -> "Niet meer gedeeld"
        n.canRead -> "Shared with you"
        else -> "No longer shared"
    }
    val body = when {
        !nl && n.canRead && by.isNotEmpty() -> "$by shared $what with you."
        !nl && n.canRead -> "You now have access to $what."
        !nl && by.isNotEmpty() -> "$by stopped sharing $what with you."
        !nl -> "You no longer have access to $what."
        n.canRead && by.isNotEmpty() -> "$by heeft $what met je gedeeld."
        n.canRead -> "Je hebt nu toegang tot $what."
        by.isNotEmpty() -> "$by deelt $what niet meer met je."
        else -> "Je hebt geen toegang meer tot $what."
    }
    return title to body
}

/** Title and body of an event notification. */
fun eventWording(n: EventNotice, lang: String): Pair<String, String> {
    val nl = lang == "nl"
    val by = who(n.by).ifEmpty { if (nl) "Iemand" else "Someone" }
    val title = if (n.title.isEmpty()) (if (nl) "een afspraak" else "an event") else "“${n.title}”"
    val time = n.start?.let { whenText(it, nl) } ?: ""
    val body = when (n.change) {
        EventChange.CREATED -> if (nl) "$by heeft $title$time toegevoegd." else "$by added $title$time."
        EventChange.UPDATED -> if (nl) "$by heeft $title$time gewijzigd." else "$by changed $title$time."
        EventChange.DESTROYED -> if (nl) "$by heeft $title$time verwijderd." else "$by removed $title$time."
    }
    return (if (nl) "Agenda" else "Calendar") to body
}

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** " (Dec 5, 11:00)" / " (5/12, 11:00)" for a JSCalendar local date-time. */
private fun whenText(start: String, nl: Boolean): String? {
    if (start.length < 16 || start[10] != 'T') return null
    val month = start.substring(5, 7).toIntOrNull() ?: return null
    val day = start.substring(8, 10).toIntOrNull() ?: return null
    val time = start.substring(11, 16)
    if (month !in 1..12 || day !in 1..31) return null
    return if (nl) " ($day/$month, $time)" else " (${MONTHS[month - 1]} $day, $time)"
}
