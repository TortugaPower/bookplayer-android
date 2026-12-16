package com.tortugapower.audiobookplayer.database

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins MIGRATION_15_16 against the v15 external_servers table (Room's own CREATE statement for it): every server
 * saved before gets its own lowercase v4 uuid and keeps everything else, and the migrated table has exactly the
 * columns Room expects from the entity, which Room checks when it opens a migrated database.
 */
@RunWith(RobolectricTestRunner::class)
class Migration15To16Test {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun columns(db: SupportSQLiteDatabase): Set<List<Any?>> =
        db.query("PRAGMA table_info(external_servers)").use { cursor ->
            buildSet {
                while (cursor.moveToNext()) {
                    add(listOf(cursor.getString(1), cursor.getString(2), cursor.getInt(3), cursor.getString(4), cursor.getInt(5)))
                }
            }
        }

    @Test
    fun migration_givesEverySavedServerItsOwnUuid() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(15) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `external_servers` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "`name` TEXT NOT NULL, `type` TEXT NOT NULL, `url` TEXT NOT NULL, `username` TEXT, `token` TEXT, " +
                            "`customHeaders` TEXT, `selectedLibraryId` TEXT, `stableId` TEXT, `userId` TEXT)"
                    )
                    db.execSQL(
                        "INSERT INTO external_servers (name, type, url, username, token, stableId, userId) VALUES " +
                            "('Home', 'JELLYFIN', 'https://jf.example.com', 'reader', 'sealed-token', 'jf-1', 'u1'), " +
                            "('Shelf', 'AUDIOBOOKSHELF', 'https://abs.example.com', 'reader', 'sealed-token-2', NULL, 'u2')"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val v4 = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        val migratedColumns = FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_15_16.migrate(db)

            val rows = db.query("SELECT name, token, stableId, uuid FROM external_servers ORDER BY id").use { cursor ->
                buildList { while (cursor.moveToNext()) add(List(4) { cursor.getString(it) }) }
            }
            assertEquals(listOf("Home", "Shelf"), rows.map { it[0] })
            assertEquals(listOf("sealed-token", "sealed-token-2"), rows.map { it[1] })
            assertEquals(listOf("jf-1", null), rows.map { it[2] })
            rows.forEach { assertTrue("a lowercase v4 uuid: ${it[3]}", v4.matches(it[3]!!)) }
            assertEquals("each its own", 2, rows.map { it[3] }.toSet().size)
            columns(db)
        }

        val roomDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val expectedColumns = try {
            columns(roomDb.openHelper.writableDatabase)
        } finally {
            roomDb.close()
        }

        assertEquals(expectedColumns, migratedColumns)
    }
}
