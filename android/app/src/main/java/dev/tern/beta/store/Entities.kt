package dev.tern.beta.store

import androidx.room.*

/** Accounts (no secrets: those live in [dev.tern.beta.auth.SecretStore]). */
@Entity(tableName = "account")
data class AccountRow(
    @PrimaryKey val key: String,
    val username: String,
    val server: String,
    /** `AuthMethod` JSON (basic / oauth with issuer, client id, token endpoint). */
    val auth: String,
    val mailAccountId: String = "",
    val displayName: String = "",
    val color: String = "",
    val position: Int = 0,
    /** Shared accounts: the own account they belong to. */
    val sharedFrom: String? = null,
    val capabilities: String = "[]",
    val sessionJson: String = "",
)

@Entity(tableName = "mailbox", primaryKeys = ["account", "id"])
data class MailboxRow(
    val account: String,
    val id: String,
    val name: String,
    val parentId: String?,
    val role: String?,
    val sortOrder: Int,
    val totalEmails: Int,
    val unreadEmails: Int,
    val totalThreads: Int,
    val unreadThreads: Int,
    val rights: String?,
)

@Entity(
    tableName = "email", primaryKeys = ["account", "id"],
    indices = [Index("account", "threadId"), Index("account", "receivedAt")],
)
data class EmailRow(
    val account: String,
    val id: String,
    val threadId: String,
    val receivedAt: Long,
    val seen: Boolean,
    val flagged: Boolean,
    /** `EmailSummary` JSON incl. keywords, category, labels. */
    val summary: String,
    val category: String,
    /** Cached keywords that matter for local filters, lower case, `,k1,k2,` form. */
    val labels: String,
    val sender: String,
    val recipients: String,
    val subject: String,
    val preview: String,
    val followUpAt: Long? = null,
    val size: Long = 0,
)

@Entity(
    tableName = "email_mailbox", primaryKeys = ["account", "emailId", "mailboxId"],
    indices = [Index("account", "mailboxId")],
)
data class EmailMailboxRow(val account: String, val emailId: String, val mailboxId: String)

@Entity(tableName = "thread", primaryKeys = ["account", "id"])
data class ThreadRow(val account: String, val id: String, val emailIds: String)

@Entity(tableName = "body", primaryKeys = ["account", "emailId"])
data class BodyRow(val account: String, val emailId: String, val data: String, val fetchedAt: Long)

@Entity(tableName = "blob", primaryKeys = ["account", "blobId"])
data class BlobRow(
    val account: String,
    val blobId: String,
    val type: String,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val data: ByteArray,
    val storedAt: Long,
)

@Entity(tableName = "sync_state", primaryKeys = ["account", "type"])
data class StateRow(val account: String, val type: String, val state: String)

/** Paging cursor per mailbox: the last fetched email and how many rows came so far. */
@Entity(tableName = "mailbox_page", primaryKeys = ["account", "mailboxId"])
data class PageRow(val account: String, val mailboxId: String, val lastId: String?, val fetched: Int, val complete: Boolean)

@Entity(tableName = "op_queue", indices = [Index("account")])
data class OpRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val account: String,
    /** `EmailOp` JSON. */
    val op: String,
    /** Emails before the op (`EmailSummary` JSON list + memberships) to roll back. */
    val snapshot: String,
    val attempts: Int = 0,
    val createdAt: Long,
)

@Entity(tableName = "identity", primaryKeys = ["account", "id"])
data class IdentityRow(val account: String, val id: String, val data: String, val dirty: Boolean = false)

@Entity(tableName = "draft")
data class DraftRow(
    @PrimaryKey val id: String,
    val account: String,
    /** `Draft` JSON. */
    val data: String,
    val updatedAt: Long,
    /** The copy in the server's Drafts (replaced on each sync). */
    val serverEmailId: String? = null,
    val dirty: Boolean = true,
)

@Entity(tableName = "draft_attachment", indices = [Index("draftId")])
data class DraftAttachmentRow(
    @PrimaryKey val id: String,
    val draftId: String,
    val name: String,
    val type: String,
    val size: Long,
    /** Local bytes until uploaded; then null and [blobId] set. */
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val data: ByteArray?,
    val blobId: String?,
    val inlineCid: String? = null,
)

@Entity(tableName = "setting")
data class SettingRow(@PrimaryKey val key: String, val value: String)

/** Generic per-account JSON documents (contacts, calendars, events, files, notes…). */
@Entity(tableName = "object", primaryKeys = ["account", "kind", "id"], indices = [Index("account", "kind")])
data class ObjectRow(
    val account: String,
    /** `contact`, `addressbook`, `calendar`, `event`, `file`, … */
    val kind: String,
    val id: String,
    /** Server JSON (null until created on the server). */
    val data: String?,
    /** Local change waiting to be pushed (kind-specific JSON). */
    val pending: String? = null,
    val deleted: Boolean = false,
    /** Sort / search text. */
    val sortKey: String = "",
    val search: String = "",
)

/** People written to (suggestions, Gravatar, screener). */
@Entity(tableName = "recipient", primaryKeys = ["account", "email"])
data class RecipientRow(val account: String, val email: String, val name: String?, val count: Int, val lastUsed: Long)

@Fts4(tokenizer = FtsOptions.TOKENIZER_UNICODE61, tokenizerArgs = ["remove_diacritics=1"])
@Entity(tableName = "email_fts")
data class EmailFts(
    val account: String,
    val emailId: String,
    val subject: String,
    val sender: String,
    val recipients: String,
    val preview: String,
    val body: String,
)

/**
 * Searching inside attachments: every attachment of a cached body that was looked at
 * (`ok` with text in [AttachmentFts], `none`, `failed`), so nothing is read twice. A row
 * with an empty [blobId] (status `email`) marks an email whose attachments were all looked at.
 */
@Entity(tableName = "attachment_text", primaryKeys = ["account", "emailId", "blobId"])
data class AttachmentTextRow(
    val account: String,
    val emailId: String,
    val blobId: String,
    val name: String?,
    val status: String,
    val indexedAt: Long,
)

/** The text read from attachments (never their bytes); only name and text are searched. */
@Fts4(tokenizer = FtsOptions.TOKENIZER_UNICODE61, tokenizerArgs = ["remove_diacritics=1"], notIndexed = ["account", "emailId", "blobId"])
@Entity(tableName = "attachment_fts")
data class AttachmentFts(
    val account: String,
    val emailId: String,
    val blobId: String,
    val name: String,
    val text: String,
)
