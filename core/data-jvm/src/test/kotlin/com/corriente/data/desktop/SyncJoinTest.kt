package com.corriente.data.desktop

import com.corriente.data.db.entity.AppSettingEntity
import com.corriente.data.sync.FileSyncFolder
import com.corriente.data.sync.SyncStateEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Подключение, повторное подключение и правки без связи: ничьи более новые данные не затираются и не теряются. */
class SyncJoinTest : SyncHarness() {

    // №2: на телефоне категорию удалили до начала синхронизации.
    @Test
    fun `типовая категория, которой нет в журнале, не остаётся на новом устройстве`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        a.categories.deleteIfUnused("seed-exp-pets")
        a.start()
        b.join()
        assertNull(b.categoryDao.getById("seed-exp-pets"))
        b.expense(cash.id, 100, "seed-exp-groceries")
        assertConverged(a, b)
    }

    // №2: категория уже использована — уходит вместе с операцией.
    @Test
    fun `строка, на которую ссылаются, выкладывается, даже если у неё ещё нет версии`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        a.categories.deleteIfUnused("seed-exp-pets")
        a.start()
        // как у устройств, подключённых прежними сборками: категория без версии уже здесь
        b.join()
        b.db.syncDao().setState(SyncStateEntity(enabled = true, applying = true))
        b.category("seed-exp-pets", "Питомцы")
        b.db.syncDao().setState(SyncStateEntity(enabled = true))
        val t = b.expense(cash.id, 100, "seed-exp-pets")
        assertConverged(a, b)
        assertEquals(100L, a.amount(t.id))
    }

    // №2: категория, созданная до подключения устройства без счетов и операций.
    @Test
    fun `своя категория нового устройства доходит до остальных`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        a.account()
        a.start()
        b.category("own", "Рыбалка")
        b.join()
        assertConverged(a, b)
        assertNotNull(a.categoryDao.getById("own"))
    }

    // №7
    @Test
    fun `объединение не возвращает заводские настройки основного устройства`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        a.account()
        a.rename("seed-exp-groceries", "Еда домой")
        a.categories.archive("seed-exp-transport")
        a.categories.deleteIfUnused("seed-exp-pets")
        a.db.currencyDao().run { update(getByCode("EUR")!!.copy(isActive = true)) }
        a.db.appSettingDao().set(AppSettingEntity("overview.categories", "a"))
        a.start()
        now += hour
        val own = b.account("Карта")
        val t = b.expense(own.id, 500, "seed-exp-groceries")
        b.db.appSettingDao().set(AppSettingEntity("overview.categories", "b"))
        b.join()
        assertConverged(a, b)
        assertEquals("Еда домой", a.categoryDao.getById("seed-exp-groceries")?.name)
        assertEquals(true, a.categoryDao.getById("seed-exp-transport")?.isArchived)
        assertNull(a.categoryDao.getById("seed-exp-pets"))
        assertEquals(true, a.db.currencyDao().getByCode("EUR")?.isActive)
        assertEquals("a", a.db.appSettingDao().get("overview.categories"))
        assertEquals(500L, a.amount(t.id))
    }

    // №4а
    @Test
    fun `повторное «Начать отсюда» не затирает чужие правки и удаления`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        val edited = a.expense(cash.id, 100)
        val deleted = a.expense(cash.id, 200)
        a.start(); b.join()
        a.engine.disable()
        now += hour
        b.setAmount(edited, 111)
        b.txns.deleteById(deleted.id)
        b.stampEdits()
        b.engine.sync()
        now += hour
        a.start()
        assertConverged(a, b)
        assertEquals(111L, a.amount(edited.id))
        assertNull(a.txns.getById(deleted.id))
    }

    // №4б
    @Test
    fun `правка, сделанная без связи раньше чужой, ей уступает, а более поздняя побеждает`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        val old = a.expense(cash.id, 100)
        val fresh = a.expense(cash.id, 200)
        a.start(); b.join()
        now += hour
        a.setAmount(old, 101)          // связи нет
        a.stampEdits()
        now += hour
        b.setAmount(old, 111)
        b.setAmount(fresh, 211)
        b.stampEdits()
        b.engine.sync()
        now += hour
        a.setAmount(fresh, 201)
        a.exec("UPDATE sync_outbox SET changed_at = $now WHERE pk = '${fresh.id}'")
        now += hour
        assertConverged(a, b)
        assertEquals(111L, a.amount(old.id))
        assertEquals(201L, b.amount(fresh.id))
    }

    // Отключали прежней сборкой: триггеры молчали, правки без обмена в очередь не попали.
    @Test
    fun `правки после отключения прежней сборкой доходят, но уступают чужим`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        val mine = a.expense(cash.id, 100)
        val both = a.expense(cash.id, 200)
        val removed = a.expense(cash.id, 300)
        a.start(); b.join()
        a.db.syncDao().setState(SyncStateEntity(enabled = false))
        a.setAmount(mine, 101)
        a.setAmount(both, 201)
        a.txns.deleteById(removed.id)
        now += hour
        b.setAmount(both, 211)
        b.stampEdits()
        b.engine.sync()
        now += hour
        a.start()
        assertConverged(a, b)
        assertEquals(101L, b.amount(mine.id))
        assertEquals(211L, a.amount(both.id))
        assertNull(b.txns.getById(removed.id))
    }

    // №12
    @Test
    fun `в новой папке выкладываются все данные, а не только правки`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        a.start(); b.join()
        val before = b.expense(cash.id, 100)
        b.engine.sync(); a.engine.sync()
        listOf(a, b).forEach { it.engine.disable() }
        val offline = b.expense(cash.id, 200)

        val c = Device("c", FileSyncFolder(tmp.newFolder()))
        val other = c.account("Другой")
        c.start()
        b.folder = c.folder
        b.join()
        assertConverged(c, b)
        assertEquals(100L, c.amount(before.id))
        assertEquals(200L, c.amount(offline.id))

        // и обратно в прежнюю папку: старые собственные пачки не откатывают более новое
        b.setAmount(before, 150)
        b.engine.sync()
        b.engine.disable()
        b.folder = a.folder
        a.engine.enable("a", primary = true, baseline = true)
        b.join()
        assertConverged(a, b)
        assertEquals(150L, a.amount(before.id))
        assertNotNull(a.accounts.getById(other.id))
    }

    @Test
    fun `пересозданная папка наполняется заново`() = runBlocking {
        val a = Device("a"); val b = Device("b")
        val cash = a.account()
        val t = a.expense(cash.id, 100)
        val gone = a.expense(cash.id, 200)
        a.start(); b.join()
        a.txns.deleteById(gone.id)
        a.engine.sync()
        listOf(a, b).forEach { it.engine.disable() }
        root.listFiles()!!.forEach { it.deleteRecursively() }
        a.start(); b.join()
        val c = Device("c")
        c.join()
        assertConverged(a, b, c)
        assertEquals(100L, c.amount(t.id))
        assertNull(b.txns.getById(gone.id))
    }
}
