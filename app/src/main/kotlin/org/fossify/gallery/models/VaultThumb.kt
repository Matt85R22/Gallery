package org.fossify.gallery.models

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

// One downscaled grid tile of vault media, kept as a WEBP blob. This is our own thumbnail
// cache (a single SQLite file, lookup by key) replacing the SAF provider's thumbnail
// generation: Cryptomator generates thumbnails with the system decoder, which refuses the
// Main10 heic written by older libheif builds and chokes its queue doing it.
@Entity(tableName = "vault_thumbs")
data class VaultThumb(
    @PrimaryKey
    @ColumnInfo(name = "key")
    val key: String,

    @ColumnInfo(name = "blob")
    val blob: ByteArray,

    @ColumnInfo(name = "bytes")
    val bytes: Int,

    @ColumnInfo(name = "last_used")
    val lastUsed: Long
)
