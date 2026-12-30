package org.fossify.gallery.interfaces

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.fossify.gallery.models.VaultAlbumCover

@Dao
interface VaultCoverDao {

    @Query("SELECT cover_path FROM vault_covers WHERE album_path = :albumPath")
    fun getCoverPath(albumPath: String): String?

    @Query("SELECT album_path, cover_path FROM vault_covers")
    fun getAll(): List<VaultAlbumCover>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(cover: VaultAlbumCover)

    @Query("DELETE FROM vault_covers WHERE album_path = :albumPath")
    fun deleteAlbum(albumPath: String)

    @Query("DELETE FROM vault_covers WHERE album_path IN (:albumPaths)")
    fun deleteAlbums(albumPaths: List<String>)
}
