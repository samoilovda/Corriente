package com.corriente.app.applock

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.corriente.data.applock.AppLockSettings
import com.corriente.data.applock.shouldPromptForUnlock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * R5.2: отслеживает переход ВСЕГО приложения (не одной Activity) из фона на передний план —
 * виджет открывает [com.corriente.app.quick.QuickExpenseActivity] отдельной Activity поверх
 * убитого процесса, и её тоже нужно запереть (критерий приёмки: «быстрый ввод — тоже под
 * замком»); переключение между СВОИМИ же Activity (например, «Настройки» → быстрый ввод, если
 * когда-нибудь появится такой переход) не должно спрашивать разблокировку повторно.
 *
 * Используется [Application.registerActivityLifecycleCallbacks], а не
 * `androidx.lifecycle:lifecycle-process` (`ProcessLifecycleOwner`) — тот не входит в список
 * разрешённых зависимостей (BUILD_PLAN.md §1.3), а нужный здесь примитив, «число запущенных
 * Activity процесса», даёт сам Android SDK без единой лишней зависимости.
 *
 * Ни одна из запертых Activity не объявляет `android:configChanges` — поворот экрана (или смена
 * темы/локали, разворачивание в split-screen) полностью пересоздаёт её: `onStop`→`onDestroy`→
 * `onCreate`→`onStart`. Без поправки этот `onStop` уводил бы [startedCount] в 0, а следующий
 * `onStart` воспринимался бы как «пришли из фона» и снова показывал бы биометрию/PIN, хотя
 * приложение экран не покидало. [pendingConfigChangeRestart] запоминает этот случай через
 * [Activity.isChangingConfigurations] и гасит ровно один следующий повторный запрос.
 */
class AppLockCoordinator(
    private val settings: () -> AppLockSettings,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) : Application.ActivityLifecycleCallbacks {

    private var startedCount = 0
    private var pendingConfigChangeRestart = false

    /**
     * `null` — решение ещё не готово (настройки ещё читаются); экран-гейт в этот момент не
     * показывает НИЧЕГО — ни контент, ни явный замок — чтобы не мигнуть настоящими данными,
     * пока асинхронная проверка не завершилась. `true` — нужен экран блокировки.
     */
    private val _locked = MutableStateFlow<Boolean?>(null)
    val locked: StateFlow<Boolean?> = _locked

    /** Проверка «спрашивать ли», начатая при возврате на экран; успешная разблокировка её отменяет. */
    private var decision: Job? = null

    override fun onActivityStarted(activity: Activity) = started()

    override fun onActivityStopped(activity: Activity) = stopped(activity.isChangingConfigurations)

    internal fun started() {
        if (startedCount == 0) {
            if (pendingConfigChangeRestart) {
                pendingConfigChangeRestart = false
            } else {
                _locked.value = null
                decision?.cancel()
                decision = scope.launch {
                    val config = settings().current()
                    val prompt = shouldPromptForUnlock(config.mode, config.lastActiveAtMs, now())
                    // Экран PIN системы мог вернуть успех раньше, чем прочитались настройки: тогда уже открыто.
                    _locked.compareAndSet(null, prompt)
                }
            }
        }
        startedCount++
    }

    internal fun stopped(changingConfigurations: Boolean) {
        if (changingConfigurations) pendingConfigChangeRestart = true
        startedCount = (startedCount - 1).coerceAtLeast(0)
        // A3.9: момент, когда приложение ушло в фон (не поворот) — от него считается «5 минут в фоне».
        // Только для открытого приложения: запертое (или ещё не решившее) временем активности не считается.
        if (startedCount == 0 && !changingConfigurations && _locked.value == false) {
            val leftAt = now()
            scope.launch { settings().recordBackground(leftAt) }
        }
    }

    /** Зовётся после успешного прохождения биометрии/PIN — открывает контент и запоминает время. */
    fun onUnlocked() {
        decision?.cancel()
        _locked.value = false
        scope.launch { settings().recordUnlock(now()) }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
