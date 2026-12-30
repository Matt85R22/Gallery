package org.fossify.gallery.databases

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import org.fossify.gallery.interfaces.VaultThumbDao
import org.fossify.gallery.models.VaultThumb

// Deliberately separate from gallery.db: a pure cache, always safe to wipe
// (hence no migrations, destructive fallback), written by background tile loaders.
@Database(entities = [VaultThumb::class], version = 1, exportSchema = false)
abstract class VaultThumbsDatabase : RoomDatabase() {

    abstract fun vaultThumbDao(): VaultThumbDao

    companion object {
        private var db: VaultThumbsDatabase? = null

        fun getInstance(context: Context): VaultThumbsDatabase {
            if (db == null) {
                synchronized(VaultThumbsDatabase::class) {
                    if (db == null) {
                        db = Room.databaseBuilder(context.applicationContext, VaultThumbsDatabase::class.java, "vault_thumbs.db")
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
