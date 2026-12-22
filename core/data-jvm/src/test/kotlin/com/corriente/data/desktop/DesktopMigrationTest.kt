package com.corriente.data.desktop

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.corriente.data.backup.BackupRepository
import com.corriente.data.db.AppDatabase
import com.corriente.data.db.entity.AccountKind
import com.corriente.data.repository.AccountRepository
import com.corriente.data.sync.SyncOutboxEntity
import com.corriente.data.sync.SyncTriggers
import com.corriente.money.CurrencyCode
import com.corriente.money.Minor
import com.corriente.money.Money
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** W1: база десктопа прошлой версии схемы открывается миграциями, а не падает; перед миграцией — копия файла (I-20). */
class DesktopMigrationTest {

    @get:Rule val tmp = TemporaryFolder()
    private val rub = CurrencyCode("RUB")

    @Test
    fun migrationsCoverEveryVersionFromEightToCurrent() {
        val versions = DESKTOP_MIGRATIONS.map { it.startVersion to it.endVersion }
        assertEquals((8 until AppDatabase.SCHEMA_VERSION).map { it to it + 1 }, versions)
    }

    /** Файл схемы [version], как его создало приложение той версии: DDL — из сохранённой схемы Room, триггеры — без времени правки. */
    private fun oldDatabase(name: String, version: Int): File {
        val file = tmp.newFile(name).also { it.delete() }
        val schema = Json.parseToJsonElement(
            File("../data/schemas/com.corriente.data.db.AppDatabase/$version.json").readText(),
        ).jsonObject.getValue("database").jsonObject
        BundledSQLiteDriver().open(file.absolutePath).use { db ->
            schema.getValue("entities").jsonArray.map { it.jsonObject }.forEach { e ->
                val table = e.getValue("tableName").jsonPrimitive.content
                val ddl = listOf(e.getValue("createSql")) +
                    e["indices"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("createSql") } +
                    e["contentSyncTriggers"]?.jsonArray.orEmpty()
                ddl.forEach { db.execSQL(it.jsonPrimitive.content.replace("\${TABLE_NAME}", table)) }
            }
            schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            SyncTriggers.createStatements(withTime = false).forEach { db.execSQL(it) }
            db.execSQL("INSERT INTO currency VALUES ('RUB', 2, 2, '₽', 1, 0)")
            db.execSQL("INSERT INTO sync_state(id, enabled, applying) VALUES (1, 1, 0)")
            db.execSQL(
                "INSERT INTO account(id, name, currency_code, kind, opening_balance_minor, color, display_order, is_archived, include_in_total) " +
                    "VALUES ('a1', 'Нал', 'RUB', 'CASH', 10000, 0, 0, 0, 1)",
            )
            db.execSQL("INSERT INTO sync_row_meta VALUES ('currency', 'RUB', '1700000000000-000000-x', 0)")
            db.execSQL("PRAGMA user_version = $version")
        }
        return file
    }

    @Test
    fun oldFilesOpenWithDataPendingChangesAndBackupCopy() = runBlocking {
        for (version in 8..9) {
            val file = oldDatabase("corriente$version.db", version)
            val db = DesktopDatabase.open(file)
            assertEquals(listOf("Нал"), db.accountDao().observeAll().first().map { it.name })
            // правка, ждавшая выгрузки до обновления, не потеряна
            assertEquals(listOf(SyncOutboxEntity("account", "a1")), db.syncDao().outbox())
            assertEquals("1700000000000-000000-x", db.syncDao().meta("currency", "RUB")?.hlc)
            // новые триггеры пишут время
            val before = System.currentTimeMillis()
            AccountRepository(db.accountDao()).create("Карта", rub, AccountKind.CARD, Money(Minor(0), rub), 0)
            val changed = db.syncDao().outbox().single { it.pk != "a1" }.changedAt
            assertTrue("$changed", changed in before - 2_000..System.currentTimeMillis() + 2_000)
            db.close()

            val copies = File(file.parentFile, "backups").listFiles().orEmpty().filter { it.name.startsWith("pre-migration-v$version-") }
            assertEquals(1, copies.size)
            BundledSQLiteDriver().open(copies.single().absolutePath).use { c ->
                c.prepare("SELECT COUNT(*) FROM account").use { st -> assertTrue(st.step()); assertEquals(1L, st.getLong(0)) }
            }
        }
    }

    // Общая папка и бэкапы остаются понятны сборкам на схеме 9: миграция 10 содержимое не меняла.
    @Test
    fun contentVersionStaysCompatibleWithSchemaNine() {
        assertEquals(9, AppDatabase.DATA_VERSION)
        assertEquals(AppDatabase.DATA_VERSION, BackupRepository.SCHEMA_VERSION)
    }

    @Test
    fun currentVersionAndNewFileAreNotCopied() {
        val fresh = tmp.newFile("fresh.db").also { it.delete() }
        assertNull(DesktopDatabase.copyBeforeMigration(fresh))
        DesktopDatabase.open(fresh).close()
        assertNull(DesktopDatabase.copyBeforeMigration(fresh))
        BundledSQLiteDriver().open(fresh.absolutePath).use { it.execSQL("PRAGMA user_version = 8") }
        assertNotNull(DesktopDatabase.copyBeforeMigration(fresh))
    }
}
