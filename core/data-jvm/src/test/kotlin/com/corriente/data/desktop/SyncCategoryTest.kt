package com.corriente.data.desktop

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Категории при встречных правках: дерево остаётся в одну степень вложенности, имена не склеивают разные категории. */
class SyncCategoryTest : SyncHarness() {

    private suspend fun three(vararg names: String): Pair<Device, Device> {
        val a = Device("a"); val b = Device("b")
        a.account()
        names.forEach { a.category(it, "Категория $it") }
        a.start(); b.join()
        return a to b
    }

    // №3: X → Y здесь, Y → Z там
    @Test
    fun `встречные перемещения не останавливают обмен`() = runBlocking {
        val (a, b) = three("x", "y", "z")
        a.move("x", "y")
        b.move("y", "z")
        val t = b.expense(b.anyAccount(), 100, "x")
        assertConverged(a, b)
        assertEquals(100L, a.amount(t.id))
        assertNull(a.categoryDao.getById("x")?.parentId)
        assertEquals("z", a.categoryDao.getById("y")?.parentId)
    }

    @Test
    fun `цикл из встречных перемещений распадается`() = runBlocking {
        val (a, b) = three("x", "y")
        a.move("x", "y")
        b.move("y", "x")
        assertConverged(a, b)
        assertNull(a.categoryDao.getById("x")?.parentId)
        assertEquals("x", a.categoryDao.getById("y")?.parentId)
    }

    @Test
    fun `слияние категории, которой на другом устройстве добавили подкатегорию`() = runBlocking {
        val (a, b) = three("from", "into", "sub", "top")
        a.move("into", "top")
        a.categories.mergeInto("from", "into")
        b.move("sub", "from")
        assertConverged(a, b)
        assertNull(b.categoryDao.getById("from"))
        assertNotNull(b.categoryDao.getById("sub"))
    }

    // родитель, поглощённый слиянием, — сама целевая категория
    @Test
    fun `слияние родителя в его же подкатегорию`() = runBlocking {
        val (a, b) = three("from", "into")
        a.categories.mergeInto("from", "into")
        b.move("into", "from")
        assertConverged(a, b)
        assertNull(b.categoryDao.getById("into")?.parentId)
    }

    // №8: оба порядка id
    @Test
    fun `пересозданная одноимённая категория остаётся`() = runBlocking {
        for ((old, new) in listOf("c-1" to "c-2", "d-2" to "d-1")) {
            createFolder()
            val (a, b) = three(old)
            a.categories.deleteIfUnused(old)
            a.category(new, "Категория $old")
            assertConverged(a, b)
            listOf(a, b).forEach {
                assertNull(it.categoryDao.getById(old))
                assertEquals("Категория $old", it.categoryDao.getById(new)?.name)
            }
        }
    }

    // №8: операция старой категории удалена в той же пачке
    @Test
    fun `пересозданная категория остаётся, даже если старая была занята`() = runBlocking {
        for ((old, new) in listOf("c-1" to "c-2", "d-2" to "d-1")) {
            createFolder()
            val (a, b) = three(old)
            val t = a.expense(a.anyAccount(), 100, old)
            settle(a, b)
            a.txns.deleteById(t.id)
            a.categories.deleteIfUnused(old)
            a.category(new, "Категория $old")
            assertConverged(a, b)
            assertNotNull(b.categoryDao.getById(new))
        }
    }

    // удаление отклонено (категорией пользуются), а имя уже занято новой — по правилу имён остаётся одна
    @Test
    fun `пересозданная категория при новой операции в старой`() = runBlocking {
        for ((old, new) in listOf("c-1" to "c-2", "d-2" to "d-1")) {
            createFolder()
            val (a, b) = three(old)
            a.categories.deleteIfUnused(old)
            a.category(new, "Категория $old")
            val t = b.expense(b.anyAccount(), 100, old)
            assertConverged(a, b)
            assertEquals(100L, a.amount(t.id))
            assertEquals(1, a.rows("SELECT id FROM category WHERE name = 'Категория $old'").size)
        }
    }

    @Test
    fun `обмен именами не сливает категории`() = runBlocking {
        val (a, b) = three("x", "y")
        a.rename("x", "временно")
        a.rename("y", "Категория x")
        a.rename("x", "Категория y")
        assertConverged(a, b)
        assertEquals("Категория y", b.categoryDao.getById("x")?.name)
        assertEquals("Категория x", b.categoryDao.getById("y")?.name)
    }
}
