package com.corriente.data.desktop

import com.corriente.data.db.writeTransaction
import com.corriente.data.sync.FileSyncFolder
import com.corriente.data.sync.SyncFolder
import com.corriente.data.sync.SyncFolderUnavailableException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** №13: сбой записи в папку не оставляет вечного пропуска в журнале. */
class SyncJournalGapTest : SyncHarness() {

    /** Папка, в которую не удаётся записать ближайшую пачку: файла нет или он недописан. */
    private class FailingFolder(private val real: SyncFolder) : SyncFolder by real {
        var failNext = false
        var leavePartial = false
        override fun write(path: String, bytes: ByteArray) {
            if (failNext && path.startsWith("changes/")) {
                failNext = false
                if (leavePartial) real.write(path, bytes.copyOf(bytes.size / 2))
                throw SyncFolderUnavailableException(java.io.IOException("нет доступа"))
            }
            real.write(path, bytes)
        }
    }

    private suspend fun Device.id() = requireNotNull(engine.deviceId())

    private suspend fun Device.cursorOf(other: Device) = db.appSettingDao().get("sync.cursor.${other.id()}")

    private suspend fun Device.lastSeq() = requireNotNull(db.appSettingDao().get("sync.seq"))

    private suspend fun joinReplacing(d: Device) = d.db.writeTransaction {
        d.engine.wipeLocalData()
        d.engine.enable(d.name, primary = false, baseline = false)
        d.engine.sync()
    }

    private fun failedWrite(partial: Boolean) = runBlocking {
        val folder = FailingFolder(FileSyncFolder(root)).apply { leavePartial = partial }
        val a = Device("a", folder); val b = Device("b")
        val cash = a.account()
        a.start(); b.join()
        val t = a.expense(cash.id, 100)
        folder.failNext = true
        assertTrue(runCatching { a.engine.sync() }.exceptionOrNull() is SyncFolderUnavailableException)
        a.expense(cash.id, 200)
        assertConverged(a, b)
        assertEquals(100L, b.amount(t.id))
        assertEquals(a.lastSeq(), b.cursorOf(a))

        val c = Device("c")
        joinReplacing(c)
        assertConverged(a, b, c)
        assertEquals(2, c.rows("SELECT id FROM txn").size)
        assertTrue("подтверждённые пачки очищаются", a.engine.cleanup().deletedFiles > 0)
    }

    @Test
    fun `после сбоя записи журнал непрерывен и «Заменить» работает`() = failedWrite(partial = false)

    @Test
    fun `недописанный файл заменяется пустой пачкой`() = failedWrite(partial = true)

    @Test
    fun `сбой самой первой выгрузки`() = runBlocking {
        val folder = FailingFolder(FileSyncFolder(root)).apply { failNext = true }
        val a = Device("a", folder); val b = Device("b")
        a.account()
        assertTrue(runCatching { a.start() }.isFailure)
        a.engine.sync()
        joinReplacing(b)
        assertConverged(a, b)
    }

    // Пропуск, оставшийся от прежней сборки, в том числе после очистки: файлы ниже снимка пропуском не считаются.
    @Test
    fun `старый пропуск закрывается вместе с полной выкладкой`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        a.start(); b.join()
        repeat(3) { a.expense(cash.id, 10L + it); a.engine.sync() }
        b.engine.sync()
        a.engine.cleanup()
        a.exec("DELETE FROM app_setting WHERE `key` = 'sync.snapshot_seq'")
        val before = a.lastSeq()
        a.engine.sync()
        assertEquals("после очистки закрывать нечего", before, a.lastSeq())

        val lost = a.expense(cash.id, 100)
        a.engine.sync()
        assertTrue(File(root, "changes/${a.id()}/${a.lastSeq().padStart(10, '0')}.json").delete())
        a.expense(cash.id, 200)
        a.engine.sync()
        assertConverged(a, b)
        assertEquals(100L, b.amount(lost.id))
        assertEquals(a.lastSeq(), b.cursorOf(a))
    }
}
