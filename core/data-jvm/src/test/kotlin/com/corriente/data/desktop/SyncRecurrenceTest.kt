package com.corriente.data.desktop

import com.corriente.data.db.entity.TxnKind
import com.corriente.data.recurrence.RecurrenceRule
import com.corriente.data.sync.FileSyncFolder
import com.corriente.data.sync.SyncFolderUnavailableException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

/** №5: сдвиг даты повторяющегося платежа не перекрывает правку или удаление правила на другом устройстве. */
class SyncRecurrenceTest : SyncHarness() {

    @Test
    fun `удаление и правка правила переживают запуск на отставшем устройстве`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        val rule = RecurrenceRule.EveryNDays(30)
        val removed = a.recurrences.create(TxnKind.EXPENSE, cash.id, null, money(100), null, rule, today)
        val edited = a.recurrences.create(TxnKind.EXPENSE, cash.id, null, money(200), null, rule, today)
        val plain = a.recurrences.create(TxnKind.EXPENSE, cash.id, null, money(300), null, rule, today)
        a.start(); b.join()
        now += hour
        a.recurrences.delete(removed.id)
        a.recurrences.update(edited.id, cash.id, null, money(250), null, rule, today)
        a.stampEdits()
        a.engine.sync()
        now += hour
        listOf(removed, edited, plain).forEach { b.recurrences.recordRun(it.id, today.plusDays(30), "txn-${it.id}") }
        b.stampEdits()
        assertConverged(a, b)
        assertNull(b.recurrences.getById(removed.id))
        assertEquals(money(250), b.recurrences.getById(edited.id)?.amount)
        // без чужой правки сдвиг доходит как раньше
        assertEquals(today.plusDays(30), a.recurrences.getById(plain.id)?.nextRunOn)
    }

    // №10, десктоп
    @Test
    fun `пропавшая общая папка — ошибка, а не пустой обмен`() {
        val folder = FileSyncFolder(File(root, "нет такой"))
        assertThrows(SyncFolderUnavailableException::class.java) { folder.list("changes") }
        assertThrows(SyncFolderUnavailableException::class.java) { folder.write("devices/a.json", ByteArray(1)) }
        assertEquals(emptyList<String>(), FileSyncFolder(root).list("changes"))
    }
}
