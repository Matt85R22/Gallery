package org.fossify.gallery.databases

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.fossify.gallery.interfaces.VaultFolderStatDao
import org.fossify.gallery.interfaces.VaultThumbDao
import org.fossify.gallery.models.VaultFolderStat
import org.fossify.gallery.models.VaultThumb

// Deliberately separate from gallery.db: a pure cache, always safe to wipe, written by
// background tile loaders. Migrations are still proper ones so a version bump does not
// throw away a freshly warmed tile cache (folder_stats added in v2).
@Database(entities = [VaultThumb::class, VaultFolderStat::class], version = 2, exportSchema = false)
abstract class VaultThumbsDatabase : RoomDatabase() {

    abstract fun vaultThumbDao(): VaultThumbDao

    abstract fun vaultFolderStatDao(): VaultFolderStatDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `folder_stats` (`path` TEXT NOT NULL, " +
                        "`media_count` INTEGER NOT NULL, `media_bytes` INTEGER NOT NULL, PRIMARY KEY(`path`))"
                )
            }
        }

        private var db: VaultThumbsDatabase? = null

        fun getInstance(context: Context): VaultThumbsDatabase {
            if (db == null) {
                synchronized(VaultThumbsDatabase::class) {
                    if (db == null) {
                        db = Room.databaseBuilder(context.applicationContext, VaultThumbsDatabase::class.java, "vault_thumbs.db")
                            .addMigrations(MIGRATION_1_2)
                            .fallbackToDestructiveMigration()
                            .build()
                    }
                }
            }
            return db!!
        }

        fun destroyInstance() {
            if (db?.isOpen == true) {
                db?.close()
            }
            db = null
        }
    }
}
