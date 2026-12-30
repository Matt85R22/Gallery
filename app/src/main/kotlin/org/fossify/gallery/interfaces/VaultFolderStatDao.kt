package org.fossify.gallery.interfaces

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.fossify.gallery.models.VaultFolderStat

@Dao
interface VaultFolderStatDao {

    @Query("SELECT * FROM folder_stats")
    fun getAll(): List<VaultFolderStat>

    @Query("SELECT COUNT(*) FROM folder_stats")
    fun getCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(stat: VaultFolderStat)

    @Query("DELETE FROM folder_stats WHERE path = :path OR path LIKE :pathPattern")
    fun deleteUnderPath(path: String, pathPattern: String)
}
