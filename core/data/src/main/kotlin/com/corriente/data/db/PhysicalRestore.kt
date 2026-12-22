package com.corriente.data.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL
import com.corriente.data.applock.AppLockMode
import com.corriente.data.sync.SyncEngine
import java.io.File
import java.util.UUID

/** Копия [source] рядом с текущей БД под временным именем; саму БД не трогает. */
internal fun stageDatabaseCopy(source: File, current: File): File {
    val staged = File(current.path + ".restoring")
    for (suffix in listOf("-wal", "-shm", "-journal")) {
        val sidecar = File(staged.path + suffix)
        check(!sidecar.exists() || sidecar.delete())
    }
    source.copyTo(staged, overwrite = true)
    File(source.path + "-wal").takeIf { it.exists() }
        ?.copyTo(File(staged.path + "-wal"), overwrite = true)
    return staged
}

/** Что переживает возврат к копии: замок и место устройства в синхронизации — но не её журнал. */
private const val KEPT_SETTINGS =
    "`key` GLOB 'app_lock.*' OR `key` IN ('sync.tree_uri', 'sync.folder_path', 'sync.device_name', 'sync.hlc', " +
        "'${SyncEngine.KEY_DEVICE_ID}', '${SyncEngine.KEY_RETIRED_IDS}')"

/**
 * Готовит временную БД [staged] к подмене текущей. Звать после копии [current]: штатный обработчик Android удаляет
 * повреждённый файл при первом же открытии.
 *
 * Замок остаётся как сейчас; текущую БД не прочитать (её и меняют из-за поломки) — замок при каждом открытии, но не
 * снятый. Синхронизация после возврата выключена, журнал забыт: старые версии строк притянули бы из папки обратно всё,
 * от чего возвращались. Что делать дальше, решает пользователь ([SyncEngine.KEY_RESTORED]).
 */
internal fun prepareRestoredDatabase(driver: SQLiteDriver, current: File, staged: File) {
    val settings = readKeptSettings(driver, current) ?: mutableMapOf("app_lock.mode" to AppLockMode.EVERY_OPEN.name)
    driver.open(staged.path).use { db ->
        val oldId = settings[SyncEngine.KEY_DEVICE_ID] ?: db.setting(SyncEngine.KEY_DEVICE_ID)
        listOf("sync_state", "sync_outbox", "sync_row_meta", "sync_deferred").filter(db::hasTable).forEach { db.execSQL("DELETE FROM $it") }
        db.execSQL("DELETE FROM app_setting WHERE `key` GLOB 'app_lock.*'")
        db.execSQL(
            "DELETE FROM app_setting WHERE `key` GLOB 'sync.*' " +
                "AND `key` NOT IN ('sync.tree_uri', 'sync.folder_path', 'sync.device_name', 'sync.hlc')",
        )
        if (oldId != null) {
            val retired = settings[SyncEngine.KEY_RETIRED_IDS].orEmpty().split(',').filter { it.isNotEmpty() } + oldId
            settings[SyncEngine.KEY_RETIRED_IDS] = retired.distinct().joinToString(",")
            settings[SyncEngine.KEY_RESTORED] = "true"
        }
        // Старое устройство могло успеть опубликовать пачки с номерами после даты снимка.
        settings[SyncEngine.KEY_DEVICE_ID] = UUID.randomUUID().toString()
        for ((key, value) in settings) {
            db.prepare("INSERT OR REPLACE INTO app_setting (`key`, value) VALUES (?, ?)").use { insert ->
                insert.bindText(1, key)
                insert.bindText(2, value)
                insert.step()
            }
        }
        db.prepare("PRAGMA wal_checkpoint(TRUNCATE)").use { check(it.step() && it.getLong(0) == 0L) }
    }
}

private fun readKeptSettings(driver: SQLiteDriver, file: File): MutableMap<String, String>? = runCatching {
    check(file.exists())
    driver.open(file.path).use { db ->
        db.prepare("SELECT `key`, value FROM app_setting WHERE $KEPT_SETTINGS").use { query ->
            buildMap { while (query.step()) put(query.getText(0), query.getText(1)) }.toMutableMap()
        }
    }
}.getOrNull()

private fun SQLiteConnection.setting(key: String): String? =
    prepare("SELECT value FROM app_setting WHERE `key` = '$key'").use { if (it.step()) it.getText(0) else null }

private fun SQLiteConnection.hasTable(name: String): Boolean =
    prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '$name'").use { it.step() }
