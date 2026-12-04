package dev.tern.beta.store

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** A list row: the newest email of a conversation (in a folder or a unified view). */
data class ListItem(val account: String, val id: String, val threadId: String, val summary: String, val category: String, val receivedAt: Long)

data class MutedArrival(val emailId: String, val mailboxId: String)

data class CategoryCount(val category: String, val total: Int, val unread: Int)

@Dao
interface AccountDao {
    @Query("SELECT * FROM account ORDER BY position, key") fun all(): Flow<List<AccountRow>>
    @Query("SELECT * FROM account ORDER BY position, key") suspend fun list(): List<AccountRow>
    @Query("SELECT * FROM account WHERE key = :key") suspend fun get(key: String): AccountRow?
    @Upsert suspend fun upsert(a: AccountRow)
    @Query("DELETE FROM account WHERE key = :key") suspend fun delete(key: String)
}

@Dao
interface MailDao {
    // --- mailboxes ---
    @Query("SELECT * FROM mailbox WHERE account = :account ORDER BY sortOrder, name") fun mailboxes(account: String): Flow<List<MailboxRow>>
    @Query("SELECT * FROM mailbox ORDER BY account, sortOrder, name") fun allMailboxes(): Flow<List<MailboxRow>>
    @Query("SELECT * FROM mailbox WHERE account = :account") suspend fun mailboxList(account: String): List<MailboxRow>
    @Query("SELECT * FROM mailbox WHERE account = :account AND role = :role LIMIT 1") suspend fun mailboxByRole(account: String, role: String): MailboxRow?
    @Query("SELECT * FROM mailbox WHERE account = :account AND id = :id") suspend fun mailbox(account: String, id: String): MailboxRow?
    @Upsert suspend fun upsertMailboxes(rows: List<MailboxRow>)
    @Query("DELETE FROM mailbox WHERE account = :account AND id IN (:ids)") suspend fun deleteMailboxes(account: String, ids: List<String>)
    @Query("DELETE FROM mailbox WHERE account = :account") suspend fun clearMailboxes(account: String)

    // --- emails ---
    @Upsert suspend fun upsertEmails(rows: List<EmailRow>)
    @Query("SELECT * FROM email WHERE account = :account AND id = :id") suspend fun email(account: String, id: String): EmailRow?
    @Query("SELECT * FROM email WHERE account = :account AND id IN (:ids)") suspend fun emails(account: String, ids: List<String>): List<EmailRow>
    @Query("SELECT * FROM email WHERE account = :account AND threadId = :threadId ORDER BY receivedAt") suspend fun threadEmails(account: String, threadId: String): List<EmailRow>
    @Query("DELETE FROM email WHERE account = :account AND id IN (:ids)") suspend fun deleteEmails(account: String, ids: List<String>)
    @Query("SELECT mailboxId FROM email_mailbox WHERE account = :account AND emailId = :id") suspend fun memberships(account: String, id: String): List<String>
    @Query("DELETE FROM email_mailbox WHERE account = :account AND emailId IN (:ids)") suspend fun clearMemberships(account: String, ids: List<String>)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun addMemberships(rows: List<EmailMailboxRow>)
    @Query("SELECT id FROM email WHERE account = :account") suspend fun allEmailIds(account: String): List<String>

    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        WHERE e.account = :account AND m.mailboxId = :mailbox
        GROUP BY e.threadId ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun threadPage(account: String, mailbox: String, limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        WHERE e.account = :account AND m.mailboxId = :mailbox AND instr(e.labels, ',${'$'}tern-note,') = 0
        ORDER BY e.receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun emailPage(account: String, mailbox: String, limit: Int, offset: Int): Flow<List<ListItem>>

    /** Newest email per conversation in every own inbox (All inboxes). */
    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'inbox'
        GROUP BY e.account, e.threadId ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun unifiedInboxes(limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'inbox'
        WHERE e.seen = 0
        GROUP BY e.account, e.threadId ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun unifiedUnread(limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND (b.role IS NULL OR b.role NOT IN ('trash', 'junk'))
        WHERE e.flagged = 1
        GROUP BY e.account, e.threadId ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun unifiedFlagged(limit: Int, offset: Int): Flow<List<ListItem>>

    /** Conversations carrying a cached keyword (labels, reply later, assigned…). */
    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND (b.role IS NULL OR b.role NOT IN ('trash', 'junk'))
        WHERE instr(e.labels, :keyword) > 0
        GROUP BY e.account, e.threadId ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun withKeyword(keyword: String, limit: Int, offset: Int): Flow<List<ListItem>>


    // Team notes (`$tern-note`) aren't rows here: the reader shows them with any message of their conversation.
    // --- "Show mail as: separate messages" (Settings::threaded = false): one row per email ---
    @Query("""
        SELECT * FROM (SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        WHERE e.account = :account AND m.mailboxId = :mailbox AND instr(e.labels, ',${'$'}tern-note,') = 0)
        WHERE category = :category ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun emailPageIn(account: String, mailbox: String, category: String, limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'inbox'
        WHERE instr(e.labels, ',${'$'}tern-note,') = 0
        GROUP BY e.account, e.id ORDER BY e.receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun unifiedInboxEmails(limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT * FROM (SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'inbox'
        WHERE instr(e.labels, ',${'$'}tern-note,') = 0
        GROUP BY e.account, e.id)
        WHERE category = :category ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun unifiedInboxEmailsIn(category: String, limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'inbox'
        WHERE e.seen = 0 AND instr(e.labels, ',${'$'}tern-note,') = 0
        GROUP BY e.account, e.id ORDER BY e.receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun unifiedUnreadEmails(limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND (b.role IS NULL OR b.role NOT IN ('trash', 'junk'))
        WHERE e.flagged = 1 AND instr(e.labels, ',${'$'}tern-note,') = 0
        GROUP BY e.account, e.id ORDER BY e.receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun unifiedFlaggedEmails(limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT e.account, e.id, e.threadId, e.summary, e.category, e.receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND (b.role IS NULL OR b.role NOT IN ('trash', 'junk'))
        WHERE instr(e.labels, :keyword) > 0 AND instr(e.labels, ',${'$'}tern-note,') = 0
        GROUP BY e.account, e.id ORDER BY e.receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun withKeywordEmails(keyword: String, limit: Int, offset: Int): Flow<List<ListItem>>

    // --- inbox tabs: a conversation's tab is its newest email's (in this mailbox) ---
    @Query("""
        SELECT * FROM (SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        WHERE e.account = :account AND m.mailboxId = :mailbox GROUP BY e.threadId)
        WHERE category = :category ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun threadPageIn(account: String, mailbox: String, category: String, limit: Int, offset: Int): Flow<List<ListItem>>

    @Query("""
        SELECT * FROM (SELECT e.account, e.id, e.threadId, e.summary, e.category, MAX(e.receivedAt) AS receivedAt
        FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'inbox'
        GROUP BY e.account, e.threadId)
        WHERE category = :category ORDER BY receivedAt DESC LIMIT :limit OFFSET :offset""")
    fun unifiedInboxesIn(category: String, limit: Int, offset: Int): Flow<List<ListItem>>

    /** Conversations per tab (unread = any unread email of the conversation there). */
    @Query("""
        SELECT category, COUNT(*) AS total, SUM(unread) AS unread FROM (
          SELECT (SUM(CASE WHEN e.seen = 0 THEN 1 ELSE 0 END) > 0) AS unread, e.category AS category, MAX(e.receivedAt) AS r
          FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
          JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId AND b.role = 'inbox'
          WHERE (:account IS NULL OR e.account = :account)
          GROUP BY e.account, e.threadId)
        GROUP BY category""")
    fun inboxCounts(account: String?): Flow<List<CategoryCount>>

    @Query("SELECT COUNT(DISTINCT e.threadId) FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id WHERE e.account = :account AND m.mailboxId = :mailbox")
    suspend fun cachedThreads(account: String, mailbox: String): Int

    // --- threads ---
    @Upsert suspend fun upsertThreads(rows: List<ThreadRow>)
    @Query("SELECT * FROM thread WHERE account = :account AND id = :id") suspend fun thread(account: String, id: String): ThreadRow?

    // --- bodies + blobs ---
    @Upsert suspend fun putBody(b: BodyRow)
    @Query("SELECT * FROM body WHERE account = :account AND emailId IN (:ids)") suspend fun bodies(account: String, ids: List<String>): List<BodyRow>
    @Query("DELETE FROM body WHERE account = :account AND emailId IN (:ids)") suspend fun deleteBodies(account: String, ids: List<String>)
    @Upsert suspend fun putBlob(b: BlobRow)
    @Query("SELECT * FROM blob WHERE account = :account AND blobId = :blobId") suspend fun blob(account: String, blobId: String): BlobRow?

    // --- state + paging ---
    @Query("SELECT state FROM sync_state WHERE account = :account AND type = :type") suspend fun state(account: String, type: String): String?
    @Upsert suspend fun putState(s: StateRow)
    @Query("DELETE FROM sync_state WHERE account = :account AND type = :type") suspend fun dropState(account: String, type: String)
    @Query("SELECT * FROM mailbox_page WHERE account = :account AND mailboxId = :mailbox") suspend fun page(account: String, mailbox: String): PageRow?
    @Upsert suspend fun putPage(p: PageRow)

    // --- op queue ---
    @Insert suspend fun enqueue(op: OpRow): Long
    @Query("SELECT * FROM op_queue WHERE account = :account ORDER BY id") suspend fun ops(account: String): List<OpRow>
    @Query("SELECT COUNT(*) FROM op_queue") fun opCount(): Flow<Int>
    @Query("DELETE FROM op_queue WHERE id = :id") suspend fun dropOp(id: Long)
    @Query("UPDATE op_queue SET attempts = attempts + 1 WHERE id = :id") suspend fun opAttempted(id: Long)
    @Query("SELECT * FROM op_queue WHERE id = :id") suspend fun op(id: Long): OpRow?

    // --- settling (end of a sync) ---
    /** Sent emails whose follow-up reminder is due (`due_follow_ups`). */
    @Query("""
        SELECT e.* FROM email e WHERE e.account = :account AND e.followUpAt IS NOT NULL AND e.followUpAt <= :now
          AND EXISTS (SELECT 1 FROM email_mailbox m JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId
                      WHERE m.account = :account AND m.emailId = e.id AND b.role = 'sent')
        ORDER BY e.followUpAt""")
    suspend fun dueFollowUps(account: String, now: Long): List<EmailRow>

    /** Inbox emails without `$muted` in a conversation with a muted email (`muted_arrivals`): email + inbox id. */
    @Query("""
        SELECT e.id AS emailId, b.id AS mailboxId FROM email e
        JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id
        JOIN mailbox b ON b.account = m.account AND b.id = m.mailboxId
        WHERE e.account = :account AND b.role = 'inbox' AND instr(e.labels, ',' || char(36) || 'muted,') = 0
          AND EXISTS (SELECT 1 FROM email o WHERE o.account = e.account AND o.threadId = e.threadId
                      AND instr(o.labels, ',' || char(36) || 'muted,') > 0)""")
    suspend fun mutedArrivals(account: String): List<MutedArrival>

    /** Cached unread emails of a folder ("Mark all as read"). */
    @Query("SELECT e.id FROM email e JOIN email_mailbox m ON m.account = e.account AND m.emailId = e.id WHERE e.account = :account AND m.mailboxId = :mailbox AND e.seen = 0")
    suspend fun unreadIn(account: String, mailbox: String): List<String>

    // --- identities ---
    @Query("SELECT * FROM identity WHERE account = :account") suspend fun identities(account: String): List<IdentityRow>
    @Query("SELECT * FROM identity") fun allIdentities(): Flow<List<IdentityRow>>
    @Upsert suspend fun putIdentities(rows: List<IdentityRow>)
    @Query("DELETE FROM identity WHERE account = :account AND id NOT IN (:keep)") suspend fun pruneIdentities(account: String, keep: List<String>)

    // --- search (FTS4) ---
    @Insert suspend fun putFts(rows: List<EmailFts>)
    @Query("DELETE FROM email_fts WHERE account = :account AND emailId IN (:ids)") suspend fun deleteFts(account: String, ids: List<String>)
    @Query("UPDATE email_fts SET body = :body WHERE account = :account AND emailId = :emailId") suspend fun setFtsBody(account: String, emailId: String, body: String)
    @RawQuery suspend fun rawList(q: androidx.sqlite.db.SupportSQLiteQuery): List<ListItem>
    /** [rawList], re-read when emails or their folders change (a saved search's list). */
    @RawQuery(observedEntities = [EmailRow::class, EmailMailboxRow::class])
    fun watchList(q: androidx.sqlite.db.SupportSQLiteQuery): Flow<List<ListItem>>

    // --- recipients ---
    @Query("SELECT * FROM recipient WHERE account = :account AND email = :email") suspend fun recipient(account: String, email: String): RecipientRow?
    @Upsert suspend fun putRecipient(r: RecipientRow)
    @Query("SELECT * FROM recipient ORDER BY count DESC, lastUsed DESC") suspend fun recipients(): List<RecipientRow>
}

@Dao
interface DraftDao {
    @Query("SELECT * FROM draft ORDER BY updatedAt DESC") fun all(): Flow<List<DraftRow>>
    @Query("SELECT * FROM draft WHERE id = :id") suspend fun get(id: String): DraftRow?
    @Query("SELECT * FROM draft WHERE account = :account AND dirty = 1") suspend fun dirty(account: String): List<DraftRow>
    @Upsert suspend fun put(d: DraftRow)
    @Query("DELETE FROM draft WHERE id = :id") suspend fun delete(id: String)
    @Query("SELECT * FROM draft_attachment WHERE draftId = :draftId") suspend fun attachments(draftId: String): List<DraftAttachmentRow>
    @Upsert suspend fun putAttachment(a: DraftAttachmentRow)
    @Query("DELETE FROM draft_attachment WHERE id = :id") suspend fun deleteAttachment(id: String)
    @Query("DELETE FROM draft_attachment WHERE draftId = :draftId") suspend fun deleteAttachments(draftId: String)
}

@Dao
interface SettingDao {
    @Query("SELECT value FROM setting WHERE key = :key") suspend fun get(key: String): String?
    @Query("SELECT value FROM setting WHERE key = :key") fun watch(key: String): Flow<String?>
    @Upsert suspend fun put(s: SettingRow)
    @Query("DELETE FROM setting WHERE key = :key") suspend fun delete(key: String)
    @Query("DELETE FROM setting WHERE key LIKE :prefix || '%'") suspend fun deletePrefix(prefix: String)
}

@Dao
interface ObjectDao {
    @Query("SELECT * FROM object WHERE account = :account AND kind = :kind AND deleted = 0 ORDER BY sortKey") fun watch(account: String, kind: String): Flow<List<ObjectRow>>
    @Query("SELECT * FROM object WHERE kind = :kind AND deleted = 0 ORDER BY sortKey") fun watchAll(kind: String): Flow<List<ObjectRow>>
    @Query("SELECT * FROM object WHERE account = :account AND kind = :kind") suspend fun list(account: String, kind: String): List<ObjectRow>
    @Query("SELECT * FROM object WHERE kind = :kind AND deleted = 0") suspend fun listAll(kind: String): List<ObjectRow>
    @Query("SELECT * FROM object WHERE account = :account AND kind = :kind AND id = :id") suspend fun get(account: String, kind: String, id: String): ObjectRow?
    @Query("SELECT * FROM object WHERE account = :account AND kind = :kind AND (pending IS NOT NULL OR deleted = 1)") suspend fun pending(account: String, kind: String): List<ObjectRow>
    @Upsert suspend fun put(rows: List<ObjectRow>)
    @Query("DELETE FROM object WHERE account = :account AND kind = :kind AND id IN (:ids)") suspend fun delete(account: String, kind: String, ids: List<String>)
    @Query("DELETE FROM object WHERE account = :account AND kind = :kind") suspend fun clear(account: String, kind: String)
    @Query("SELECT * FROM object WHERE kind = :kind AND deleted = 0 AND instr(search, :term) > 0 LIMIT :limit") suspend fun search(kind: String, term: String, limit: Int): List<ObjectRow>
}

/** Where a search matched inside an attachment; the matched words between \u0002 and \u0003. */
data class AttachmentHit(val emailId: String, val blobId: String, val name: String?, val snippet: String)

data class BodyData(val emailId: String, val data: String)

/** Searching inside attachments (port of `db/attachtext.rs`). */
@Dao
interface AttachTextDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(row: AttachmentTextRow)
    @Insert suspend fun putFts(row: AttachmentFts)
    @Query("DELETE FROM attachment_fts WHERE account = :account AND emailId = :emailId AND blobId = :blobId")
    suspend fun deleteFts(account: String, emailId: String, blobId: String)

    /** The attachments of this email looked at so far (blob ids). */
    @Query("SELECT blobId FROM attachment_text WHERE account = :account AND emailId = :emailId")
    suspend fun done(account: String, emailId: String): List<String>

    /** Of these emails, the ones with any row (their attachments were looked at). */
    @Query("SELECT DISTINCT emailId FROM attachment_text WHERE account = :account AND emailId IN (:ids)")
    suspend fun touched(account: String, ids: List<String>): List<String>

    /** Cached bodies with attachments not all looked at yet, newest mail first. */
    @Query("""
        SELECT b.emailId AS emailId, b.data AS data FROM body b JOIN email e ON e.account = b.account AND e.id = b.emailId
        WHERE b.account = :account AND instr(b.data, '"attachments":[{') > 0
          AND NOT EXISTS (SELECT 1 FROM attachment_text t WHERE t.account = b.account AND t.emailId = b.emailId AND t.blobId = '')
        ORDER BY e.receivedAt DESC LIMIT :limit""")
    suspend fun toRead(account: String, limit: Int): List<BodyData>

    /** Where [match] (an FTS4 query) occurs in the attachments of this email. */
    @Query("""
        SELECT emailId, blobId, name, snippet(attachment_fts, char(2), char(3), '…', 4, 14) AS snippet
        FROM attachment_fts WHERE attachment_fts MATCH :match AND account = :account AND emailId = :emailId LIMIT 3""")
    suspend fun hits(account: String, emailId: String, match: String): List<AttachmentHit>

    /** Attachments whose name or text matches (the Attachments view): `account|blobId`. */
    @Query("SELECT account || '|' || blobId FROM attachment_fts WHERE attachment_fts MATCH :match LIMIT 5000")
    suspend fun matchingBlobs(match: String): List<String>

    /** Forget what was read for emails no longer cached. */
    @Query("DELETE FROM attachment_fts WHERE account = :account AND emailId NOT IN (SELECT id FROM email WHERE account = :account)")
    suspend fun pruneFts(account: String)
    @Query("DELETE FROM attachment_text WHERE account = :account AND emailId NOT IN (SELECT id FROM email WHERE account = :account)")
    suspend fun pruneText(account: String)
}

@Database(
    entities = [
        AccountRow::class, MailboxRow::class, EmailRow::class, EmailMailboxRow::class, ThreadRow::class,
        BodyRow::class, BlobRow::class, StateRow::class, PageRow::class, OpRow::class, IdentityRow::class,
        DraftRow::class, DraftAttachmentRow::class, SettingRow::class, ObjectRow::class, RecipientRow::class,
        EmailFts::class, AttachmentTextRow::class, AttachmentFts::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class TernDb : RoomDatabase() {
    abstract fun accounts(): AccountDao
    abstract fun mail(): MailDao
    abstract fun drafts(): DraftDao
    abstract fun settings(): SettingDao
    abstract fun objects(): ObjectDao
    abstract fun attachText(): AttachTextDao
}
