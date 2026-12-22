package com.corriente.app.applock

import com.corriente.data.applock.AppLockMode
import com.corriente.data.applock.AppLockSettings
import com.corriente.data.db.dao.AppSettingDao
import com.corriente.data.db.entity.AppSettingEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Замок: время активности считается только для открытого приложения. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLockCoordinatorTest {

    private class FakeDao : AppSettingDao {
        val rows = MutableStateFlow<Map<String, String>>(emptyMap())
        override suspend fun set(setting: AppSettingEntity) { rows.value += setting.key to setting.value }
        override suspend fun get(key: String): String? = rows.value[key]
        override fun observe(key: String): Flow<String?> = rows.map { it[key] }
        override suspend fun delete(key: String) { rows.value -= key }
        override fun observeAll(): Flow<List<AppSettingEntity>> = rows.map { m -> m.map { AppSettingEntity(it.key, it.value) } }
        override suspend fun getAll(): List<AppSettingEntity> = rows.value.map { AppSettingEntity(it.key, it.value) }
        override suspend fun deleteAll() { rows.value = emptyMap() }
    }

    private val minute = 60_000L
    private var now = 100 * minute
    private val settings = AppLockSettings(FakeDao())

    private suspend fun TestScope.coordinator(mode: AppLockMode): AppLockCoordinator {
        settings.setMode(mode)
        settings.recordUnlock(now - 60 * minute)
        return AppLockCoordinator({ settings }, this) { now }
    }

    private fun TestScope.start(c: AppLockCoordinator): Boolean? { c.started(); runCurrent(); return c.locked.value }
    private fun TestScope.stop(c: AppLockCoordinator, rotation: Boolean = false) { c.stopped(rotation); runCurrent() }

    @Test
    fun `запертое приложение остаётся запертым после ухода в фон`() = runTest {
        val c = coordinator(AppLockMode.AFTER_5_MINUTES)
        assertEquals(true, start(c))
        stop(c)
        now += 1_000
        assertEquals(true, start(c))
    }

    @Test
    fun `уход до решения о замке не считается активностью`() = runTest {
        val c = coordinator(AppLockMode.AFTER_5_MINUTES)
        c.started()
        c.stopped(false)
        now += 1_000
        assertEquals(true, start(c))
    }

    @Test
    fun `открытое приложение помнит уход в фон пять минут`() = runTest {
        val c = coordinator(AppLockMode.AFTER_5_MINUTES)
        start(c)
        c.onUnlocked(); runCurrent()
        now += 20 * minute
        stop(c)
        now += 4 * minute
        assertEquals(false, start(c))
        stop(c)
        now += 5 * minute
        assertEquals(true, start(c))
    }

    @Test
    fun `успех на системном экране PIN не перекрывается запоздавшей проверкой`() = runTest {
        val c = coordinator(AppLockMode.EVERY_OPEN)
        assertEquals(true, start(c))
        stop(c)          // поверх — системный экран PIN
        c.started()      // вернулись, настройки ещё читаются
        c.onUnlocked()
        runCurrent()
        assertEquals(false, c.locked.value)
    }

    @Test
    fun `поворот экрана не меняет решение`() = runTest {
        val c = coordinator(AppLockMode.EVERY_OPEN)
        start(c)
        c.onUnlocked(); runCurrent()
        stop(c, rotation = true)
        assertEquals(false, start(c))
    }
}
