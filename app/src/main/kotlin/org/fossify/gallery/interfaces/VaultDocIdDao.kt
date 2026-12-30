package org.fossify.gallery.interfaces

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.fossify.gallery.models.VaultDocId

@Dao
interface VaultDocIdDao {

    @Query("SELECT doc_id FROM doc_ids WHERE path = :path COLLATE NOCASE")
    fun getDocId(path: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(ids: List<VaultDocId>)

    @Query("DELETE FROM doc_ids WHERE path = :path")
    fun deletePath(path: String)

    @Query("DELETE FROM doc_ids WHERE path = :path OR path LIKE :pathPattern")
    fun deleteUnderPath(path: String, pathPattern: String)

    @Query("SELECT COUNT(*) FROM doc_ids")
    fun getCount(): Int
}
