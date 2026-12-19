package com.corriente.data.db

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.util.UUID

internal fun stageDatabaseCopy(source: File, current: File, driver: SQLiteDriver?): File {
    val staged = File(current.path + ".restoring")
    for (suffix in listOf("-wal", "-shm", "-journal")) {
        val sidecar = File(staged.path + suffix)
        check(!sidecar.exists() || sidecar.delete())
    }
    source.copyTo(staged, overwrite = true)
    File(source.path + "-wal").takeIf { it.exists() }
        ?.copyTo(File(staged.path + "-wal"), overwrite = true)
    if (driver != null) prepareRestoredSettings(driver, current, staged)
    return staged
}

/** Исправляем только временную БД. Ошибка чтения замка не должна приводить к его отключению. */
private fun prepareRestoredSettings(driver: SQLiteDriver, current: File, staged: File) {
    val settings = mutableMapOf<String, String>()
    if (current.exists()) {
        driver.open(current.path).use { db ->
            db.prepare("SELECT `key`, value FROM app_setting WHERE `key` GLOB 'app_lock.*'").use { query ->
                while (query.step()) settings[query.getText(0)] = query.getText(1)
            }
        }
    }
    driver.open(staged.path).use { db ->
        db.execSQL("DELETE FROM app_setting WHERE `key` GLOB 'app_lock.*' OR `key` IN ('sync.seq', 'sync.card_at')")
        // Старое устройство могло успеть опубликовать пачки с номерами после даты снимка.
        settings["sync.device_id"] = UUID.randomUUID().toString()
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
