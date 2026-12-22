package com.corriente.data.desktop

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.corriente.data.db.entity.AppSettingEntity
import com.corriente.data.db.prepareRestoredDatabase
import com.corriente.data.db.stageDatabaseCopy
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.repository.AccountRepository
import com.corriente.data.repository.TxnRepository
import com.corriente.data.sync.FileSyncFolder
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.first
import java.io.File
import java.time.LocalDate
import com.corriente.data.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
        val staged = stageDatabaseCopy(source, current)
        prepareRestoredDatabase(BundledSQLiteDriver(), current, staged)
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

    private val rub = CurrencyCode("RUB")

    private fun restore(copy: File, current: File): File =
        stageDatabaseCopy(copy, current).also { prepareRestoredDatabase(BundledSQLiteDriver(), current, it) }

    // №14: после возврата обмен притягивал из папки всё, от чего возвращались.
    @Test fun restoredDataSurviveNextStartUntilSyncIsEnabledAgain() = runBlocking {
        val folder = FileSyncFolder(tmp.newFolder("sync"))
        val live = tmp.root.resolve("live.db")
        val copy = tmp.root.resolve("copy.db")
        val day = LocalDate.of(2026, 10, 1)
        var db = DesktopDatabase.open(live)
        val account = AccountRepository(db.accountDao()).create("Нал", rub, AccountKind.CASH, Money(Minor(0), rub), 0)
        val kept = TxnRepository(db.txnDao(), db.accountDao()).addExpense(account.id, Money(Minor(100), rub), null, day, null)
        SyncEngine(db, folder).run { enable("Телефон", primary = true, baseline = true); sync() }
        db.close()
        live.copyTo(copy)
        db = DesktopDatabase.open(live)
        TxnRepository(db.txnDao(), db.accountDao()).run {
            deleteById(kept.id)
            addExpense(account.id, Money(Minor(999), rub), null, day, null)
        }
        SyncEngine(db, folder).sync()
        db.close()

        db = DesktopDatabase.open(restore(copy, live))
        try {
            val txns = TxnRepository(db.txnDao(), db.accountDao())
            val engine = SyncEngine(db, folder)
            assertFalse(engine.isEnabled())
            assertEquals("true", db.appSettingDao().get(SyncEngine.KEY_RESTORED))
            assertEquals(listOf(kept), txns.observeAll().first())
            assertNull(engine.otherPrimary()) // своя прежняя карточка — не другое устройство

            // «начать заново» в новой папке: данные копии остаются, пояснение уходит
            val fresh = SyncEngine(db, FileSyncFolder(tmp.newFolder("sync2")))
            fresh.enable("Телефон", primary = true, baseline = true)
            fresh.sync()
            assertEquals(listOf(kept), txns.observeAll().first())
            assertNull(db.appSettingDao().get(SyncEngine.KEY_RESTORED))
        } finally {
            db.close()
        }
    }

    // №15: текущая база повреждена или пуста — ради этого к копии и возвращаются; замок при этом не снимается.
    @Test fun brokenCurrentDatabaseDoesNotBlockRestoreAndKeepsLock() = runBlocking {
        val copy = tmp.root.resolve("copy.db")
        DesktopDatabase.open(copy).run { appSettingDao().set(AppSettingEntity("app_lock.mode", "OFF")); close() }
        for ((name, bytes) in listOf("garbage.db" to ByteArray(8192) { 7 }, "empty.db" to ByteArray(0))) {
            val current = tmp.root.resolve(name).apply { writeBytes(bytes) }
            val db = DesktopDatabase.open(restore(copy, current))
            try {
                assertEquals("EVERY_OPEN", db.appSettingDao().get("app_lock.mode"))
                assertNull(db.appSettingDao().get(SyncEngine.KEY_RESTORED)) // синхронизации и не было
            } finally {
                db.close()
            }
        }
    }

    @Test fun unusableCopyIsRejected() {
        val live = tmp.root.resolve("live.db")
        DesktopDatabase.open(live).run { runBlocking { appSettingDao().set(AppSettingEntity("k", "v")) }; close() }
        val before = live.readBytes()
        val copy = tmp.root.resolve("copy.db").apply { writeBytes(ByteArray(8192) { 7 }) }
        assertThrows(Exception::class.java) { restore(copy, live) }
        assertTrue(before.contentEquals(live.readBytes()))
    }
}
