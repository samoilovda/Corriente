package com.corriente.app

import android.app.Application
import com.corriente.app.applock.AppLockCoordinator
import com.corriente.app.backup.AutoBackupScheduler
import com.corriente.app.backup.ShareBackupCache
import com.corriente.app.recurring.RecurrenceScheduler
import com.corriente.app.sync.SyncScheduler
import com.corriente.app.widget.WidgetUpdater
import com.corriente.widget.QuickAddWidget
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

class CorrienteApplication : Application() {
    lateinit var container: AppContainer
        private set

    /** R4.0: публичный, чтобы [com.corriente.app.widget.WidgetRefreshReceiver] мог дёрнуть пере-проверку. */
    lateinit var widgetUpdater: WidgetUpdater
        private set

    /**
     * R5.2: одно на процесс решение «показывать ли экран блокировки» — общее для
     * [MainActivity] и полупрозрачных Activity быстрого ввода из виджета, см.
     * [com.corriente.app.applock.AppLockGate].
     */
    lateinit var appLockCoordinator: AppLockCoordinator
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(AppLocale.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        widgetUpdater = WidgetUpdater(this, container)
        widgetUpdater.start()

        appLockCoordinator = AppLockCoordinator({ container.appLockSettings }, appScope)
        registerActivityLifecycleCallbacks(appLockCoordinator)

        // R2.4: воркер материализации повторяющихся операций — раз в сутки, безусловно.
        RecurrenceScheduler.apply(this)
        // W7: новое или изменённое правило с наступившей датой — операция появляется сразу, а не со следующей суточной.
        container.recurrenceRepository.observeAll()
            .map { rules -> com.corriente.app.recurring.anyRecurrenceDue(rules, java.time.LocalDate.now()) }
            .filter { it }
            .onEach { RecurrenceScheduler.runNow(this) }
            .launchIn(appScope)

        // R1.2: временные файлы «Отправить бэкап» старше суток чистятся на следующем запуске,
        // а не сразу после отправки — принимающее приложение читает URI асинхронно.
        appScope.launch(Dispatchers.IO) { ShareBackupCache.cleanOldFiles(ShareBackupCache.dir(this@CorrienteApplication)) }

        // T5.1: держим расписание автобэкапа в соответствии с настройками. F1.3: только по
        // изменению полей, влияющих на расписание — иначе запись статуса последнего запуска
        // (Room переизлучает весь app_setting) пересобирала бы воркер на каждом бэкапе.
        // Синхронизация: расписание по включателю; после локальной записи — обмен через ~10 с (новая запись сдвигает его).
        container.syncController.enabled
            .distinctUntilChanged()
            .onEach { enabled -> SyncScheduler.apply(this, enabled) }
            .launchIn(appScope)
        combine(container.syncController.enabled, container.syncController.outboxCount) { enabled, pending -> enabled && pending > 0 }
            .filter { it }
            .onEach { SyncScheduler.requestSoon(this) }
            .launchIn(appScope)

        container.autoBackupSettings.config
            .map { it.enabled to it.treeUri }
            .distinctUntilChanged()
            .onEach { AutoBackupScheduler.apply(this, container.autoBackupSettings.current()) }
            .launchIn(appScope)

        // Виджет «−/+» ставит «−» под большой палец — у правого края, у левшей у левого; перерисовываем при
        // смене настройки (и на старте — на случай, если её меняли до обновления приложения).
        UiPrefs.leftHanded(this)
            .onEach { QuickAddWidget().updateAll(this) }
            .launchIn(appScope)
    }
}
