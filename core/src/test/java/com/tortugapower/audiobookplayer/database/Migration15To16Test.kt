package com.tortugapower.audiobookplayer.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Pins MIGRATION_15_16 (same approach as Migration9To10Test): a saved server keeps its token, with no session. */
@RunWith(RobolectricTestRunner::class)
class Migration15To16Test {

    @Test
    fun migration_addsNullableRefreshToken_keepingExistingRows() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(ApplicationProvider.getApplicationContext<Context>())
            .name(null) // in-memory
            .callback(object : SupportSQLiteOpenHelper.Callback(15) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE external_servers (id INTEGER NOT NULL PRIMARY KEY, url TEXT NOT NULL, token TEXT)")
                    db.execSQL("INSERT INTO external_servers VALUES (1, 'https://abs.example.com', 'bpenc1:legacy')")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_15_16.migrate(db)

            db.query("SELECT token, refreshToken FROM external_servers").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("bpenc1:legacy", cursor.getString(0))
                assertTrue(cursor.isNull(1))
            }
        }
    }
}
