package com.corriente.data.desktop

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.corriente.data.db.entity.AppSettingEntity
import com.corriente.data.db.stageDatabaseCopy
import com.corriente.data.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhysicalRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun physicalRestoreKeepsCurrentLockAndStartsNewSequence() = runBlocking {
        val source = tmp.root.resolve("copy.db")
        val current = tmp.root.resolve("live.db")
        for (file in listOf(source, current)) {
            val db = DesktopDatabase.open(file)
            try {
                val settings = db.appSettingDao()
                settings.set(AppSettingEntity("app_lock.mode", if (file == source) "OFF" else "EVERY_OPEN"))
                settings.set(AppSettingEntity(SyncEngine.KEY_DEVICE_ID, "old"))
                settings.set(AppSettingEntity("sync.seq", if (file == source) "1" else "12"))
                if (file == source) settings.set(AppSettingEntity("app_lock.last_unlock_at", "500"))
            } finally {
                db.close()
            }
        }
        val staged = stageDatabaseCopy(source, current, BundledSQLiteDriver())
        val restored = DesktopDatabase.open(staged)
        try {
            val settings = restored.appSettingDao()
            assertEquals("EVERY_OPEN", settings.get("app_lock.mode"))
            assertNull(settings.get("app_lock.last_unlock_at"))
            assertNotEquals("old", requireNotNull(settings.get(SyncEngine.KEY_DEVICE_ID)))
            assertNull(settings.get("sync.seq"))
        } finally {
            restored.close()
        }
    }
}
