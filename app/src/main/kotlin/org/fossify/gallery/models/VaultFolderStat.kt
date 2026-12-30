package org.fossify.gallery.models

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

// Media count + total bytes of one vault folder, computed from listing metadata (no
// downloads). Persisted so folder scans can skip re-listing albums that were already
// counted (slice9): refreshed when the album is opened or a full rescan is forced.
@Entity(tableName = "folder_stats")
data class VaultFolderStat(
    @PrimaryKey
    @ColumnInfo(name = "path")
    val path: String,

    @ColumnInfo(name = "media_count")
    val mediaCount: Int,

    @ColumnInfo(name = "media_bytes")
    val mediaBytes: Long
)
