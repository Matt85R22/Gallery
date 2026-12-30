package org.fossify.gallery.models

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

// Persistent path -> SAF document id map (slice12). Cryptomator 3.x keeps these ids in its
// own Room table and guarantees they survive lock/unlock (and renames), so we can cache
// them across process starts and skip the multi-minute discovery walk. Rows for vanished
// nodes self-heal: an ENOENT on an id drops it and re-lists the parent once.
@Entity(tableName = "doc_ids")
data class VaultDocId(
    @PrimaryKey
    @ColumnInfo(name = "path")
    val path: String,

    @ColumnInfo(name = "doc_id")
    val docId: String
)
