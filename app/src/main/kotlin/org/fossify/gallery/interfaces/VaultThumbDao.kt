package org.fossify.gallery.interfaces

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.fossify.gallery.models.VaultThumb

@Dao
interface VaultThumbDao {
    @Query("SELECT * FROM vault_thumbs WHERE key = :key")
    fun getByKey(key: String): VaultThumb?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(thumb: VaultThumb)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(thumbs: List<VaultThumb>)

    @Query("UPDATE vault_thumbs SET last_used = :now WHERE key = :key")
    fun touch(key: String, now: Long)

    @Query("SELECT COUNT(*) FROM vault_thumbs")
    fun getCount(): Int

    @Query("SELECT IFNULL(SUM(bytes), 0) FROM vault_thumbs")
    fun getTotalBytes(): Long

    @Query("DELETE FROM vault_thumbs WHERE key IN (SELECT key FROM vault_thumbs ORDER BY last_used ASC LIMIT :count)")
    fun deleteOldest(count: Int)
}
