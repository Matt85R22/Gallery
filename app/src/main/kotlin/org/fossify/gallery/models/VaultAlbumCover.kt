package org.fossify.gallery.models

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

// A cover image picked by the user for a vault album (from the photo detail menu). It wins
// over the automatic "newest eligible media" choice until replaced; the folder grid shows
// its tile like any other, so a chosen file bigger than the auto-preview cap still renders.
@Entity(tableName = "vault_covers")
data class VaultAlbumCover(
    @PrimaryKey
    @ColumnInfo(name = "album_path")
    val albumPath: String,

    @ColumnInfo(name = "cover_path")
    val coverPath: String,
)
