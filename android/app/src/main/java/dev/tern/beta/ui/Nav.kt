package dev.tern.beta.ui

import dev.tern.core.model.Address

/** Tern's modules (bottom bar on phones), like the desktop rail. */
enum class Module(val title: String) { TODAY("Today"), MAIL("Mail"), CALENDAR("Calendar"), CONTACTS("Contacts"), FILES("Files") }

/**
 * What a module may ask of the app shell (implemented in MainActivity). Modules never
 * navigate by themselves outside their own screens.
 */
interface Nav {
    fun module(m: Module)
    /** Opens a conversation in Mail (by any email of it). */
    fun openMail(account: String, emailId: String, threadId: String)
    /** Opens the mail list on a place (folder, view, search). */
    fun openPlace(place: Place)
    /** New message, optionally prefilled. */
    fun compose(account: String? = null, to: List<Address> = emptyList(), subject: String = "", body: String = "", attachBlobs: List<AttachBlob> = emptyList())
    /** Opens an existing local draft in the composer (e.g. a bounce's "Send again"). */
    fun openDraft(account: String, draftId: String) {}
    fun openSettings(page: String? = null)
    /** Back in the shell's stack (closes the module's pushed screen). */
    fun back()
    /** A short message at the bottom; [action] runs when its button is pressed. */
    fun toast(text: String, actionLabel: String? = null, action: (() -> Unit)? = null)
}

/** A server blob to attach (forward from Files, a calendar's .ics, …). */
data class AttachBlob(val account: String, val blobId: String, val name: String, val type: String, val size: Long)
