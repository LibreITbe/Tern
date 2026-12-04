package dev.tern.beta.store

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Schema changes, one [Migration] per version step (never destructive: the cache holds
 * queued actions and local drafts). The SQL is the `createSql` Room exports to
 * `app/schemas/…/<version>.json`; copy it from there so Room's schema check passes.
 */
object Migrations {
    /** v2: searching inside attachments (`attachment_text`, `attachment_fts`). */
    val V1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `attachment_text` (`account` TEXT NOT NULL, `emailId` TEXT NOT NULL, " +
                    "`blobId` TEXT NOT NULL, `name` TEXT, `status` TEXT NOT NULL, `indexedAt` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`account`, `emailId`, `blobId`))",
            )
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS `attachment_fts` USING FTS4(`account` TEXT NOT NULL, `emailId` TEXT NOT NULL, " +
                    "`blobId` TEXT NOT NULL, `name` TEXT NOT NULL, `text` TEXT NOT NULL, tokenize=unicode61 `remove_diacritics=1`, " +
                    "notindexed=`account`, notindexed=`emailId`, notindexed=`blobId`)",
            )
        }
    }

    val ALL = arrayOf(V1_2)
}
