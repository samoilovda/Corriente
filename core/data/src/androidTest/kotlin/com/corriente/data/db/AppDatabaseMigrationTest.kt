package com.corriente.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * Каркас проверки миграций (ARCHITECTURE.md ADR-008, инвариант I-20). Пока есть только
 * версия 1 — здесь нечего мигрировать, тест проверяет, что схема, которую генерирует
 * [AppDatabase], совпадает с закоммиченным экспортом в core/data/schemas/1.json
 * (MigrationTestHelper сверяет это автоматически при createDatabase).
 *
 * Когда появится версия 2: скопировать структуру этого теста, добавить
 * `helper.runMigrationsAndValidate(TEST_DB, 2, true, AppDatabase.MIGRATION_1_2)`
 * и заполнить БД версии 1 тестовыми данными перед миграцией, чтобы проверить, что они
 * пережили переход (а не просто что schema-файл валиден).
 *
 * ВНИМАНИЕ: это инструментальный тест (src/androidTest) — требует подключённого устройства
 * или эмулятора. В среде без Android SDK (см. README "Известное ограничение окружения")
 * не запускался и не мог быть запущен; проверить в Android Studio.
 */
class AppDatabaseMigrationTest {

    private val testDbName = "migration-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun schemaAtVersion1MatchesExportedSchema() {
        // Бросит исключение, если реальная схема AppDatabase разошлась с core/data/schemas/1.json.
        helper.createDatabase(testDbName, 1).close()
    }

    // F1.5 — миграция v1 → v2 добавляет category.import_batch_id и не теряет данные.
    @Test
    fun migration1to2AddsImportBatchIdAndKeepsRows() {
        helper.createDatabase(testDbName, 1).apply {
            execSQL(
                """
                INSERT INTO category(id, name, kind, parent_id, color, origin, display_order, is_archived)
                VALUES ('c1', 'Еда', 'EXPENSE', NULL, 0, 'USER', 0, 0)
                """.trimIndent(),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDbName, 2, true, AppDatabase.MIGRATION_1_2)

        db.query("SELECT name, import_batch_id FROM category WHERE id = 'c1'").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals("Еда", c.getString(0))
            assertNull(if (c.isNull(1)) null else c.getString(1)) // новая колонка = NULL у старой строки
        }
        db.close()
    }

    // R2.1 — миграция v2 → v3 создаёт `txn_fts`, наполняет её существующими операциями и держит
    // в синхроне через триггеры на будущих вставках/правках/удалениях.
    @Test
    fun migration2to3CreatesFtsTableAndBackfillsExistingNotes() {
        helper.createDatabase(testDbName, 2).apply {
            execSQL(
                """
                INSERT INTO currency(code, minor_units, display_scale, symbol, is_active, display_order)
                VALUES ('RUB', 2, 2, '₽', 1, 0)
                """.trimIndent(),
            )
            execSQL(
                """
                INSERT INTO account(id, name, currency_code, kind, opening_balance_minor, color, display_order, is_archived, include_in_total)
                VALUES ('a1', 'Наличные', 'RUB', 'CASH', 0, 0, 0, 0, 1)
                """.trimIndent(),
            )
            execSQL(
                """
                INSERT INTO txn(id, kind, date, created_at, updated_at, account_id, amount_minor, currency_code, note)
                VALUES ('t1', 'EXPENSE', '2026-01-01', 0, 0, 'a1', 100, 'RUB', 'кофе с молоком')
                """.trimIndent(),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDbName, 3, true, AppDatabase.MIGRATION_2_3)

        // Существующая до миграции заметка нашлась поиском (бэкфилл).
        db.query("SELECT docid FROM txn_fts WHERE txn_fts MATCH 'кофе*'").use { c ->
            assertEquals(true, c.moveToFirst())
        }

        // Новая операция синхронизируется в txn_fts автоматически (AFTER INSERT).
        db.execSQL(
            """
            INSERT INTO txn(id, kind, date, created_at, updated_at, account_id, amount_minor, currency_code, note)
            VALUES ('t2', 'EXPENSE', '2026-01-02', 0, 0, 'a1', 200, 'RUB', 'такси домой')
            """.trimIndent(),
        )
        db.query("SELECT docid FROM txn_fts WHERE txn_fts MATCH 'такси*'").use { c ->
            assertEquals(true, c.moveToFirst())
        }

        // Удаление операции убирает её из индекса (BEFORE DELETE).
        db.execSQL("DELETE FROM txn WHERE id = 't2'")
        db.query("SELECT docid FROM txn_fts WHERE txn_fts MATCH 'такси*'").use { c ->
            assertEquals(false, c.moveToFirst())
        }
        db.close()
    }

    // R2.3 — миграция v3 → v4 создаёт таблицу `budget` (бюджеты по категориям).
    @Test
    fun migration3to4CreatesBudgetTable() {
        helper.createDatabase(testDbName, 3).apply {
            execSQL(
                """
                INSERT INTO currency(code, minor_units, display_scale, symbol, is_active, display_order)
                VALUES ('RUB', 2, 2, '₽', 1, 0)
                """.trimIndent(),
            )
            execSQL(
                """
                INSERT INTO category(id, name, kind, parent_id, color, origin, display_order, is_archived)
                VALUES ('food', 'Еда', 'EXPENSE', NULL, 0, 'USER', 0, 0)
                """.trimIndent(),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDbName, 4, true, AppDatabase.MIGRATION_3_4)

        db.execSQL(
            """
            INSERT INTO budget(id, category_id, currency_code, amount_minor, period, starts_on)
            VALUES ('b1', 'food', 'RUB', 1000000, 'MONTH', '2026-09-01')
            """.trimIndent(),
        )
        db.query("SELECT category_id, amount_minor FROM budget WHERE id = 'b1'").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals("food", c.getString(0))
            assertEquals(1000000, c.getLong(1))
        }

        // Бюджет «на всё» — category_id может быть NULL.
        db.execSQL(
            """
            INSERT INTO budget(id, category_id, currency_code, amount_minor, period, starts_on)
            VALUES ('b2', NULL, 'RUB', 5000000, 'MONTH', '2026-09-01')
            """.trimIndent(),
        )
        db.query("SELECT category_id FROM budget WHERE id = 'b2'").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals(true, c.isNull(0))
        }
        db.close()
    }

    // R2.4 — миграция v4 → v5 создаёт таблицу `recurrence` (повторяющиеся операции).
    @Test
    fun migration4to5CreatesRecurrenceTable() {
        helper.createDatabase(testDbName, 4).apply {
            execSQL(
                """
                INSERT INTO currency(code, minor_units, display_scale, symbol, is_active, display_order)
                VALUES ('RUB', 2, 2, '₽', 1, 0)
                """.trimIndent(),
            )
            execSQL(
                """
                INSERT INTO account(id, name, currency_code, kind, opening_balance_minor, color, display_order, is_archived, include_in_total)
                VALUES ('a1', 'Карта', 'RUB', 'CARD', 0, 0, 0, 0, 1)
                """.trimIndent(),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDbName, 5, true, AppDatabase.MIGRATION_4_5)

        db.execSQL(
            """
            INSERT INTO recurrence(id, kind, account_id, category_id, amount_minor, currency_code, note, rule_type, day_of_month, interval_days, next_run_on, last_created_txn_id)
            VALUES ('r1', 'EXPENSE', 'a1', NULL, 5000000, 'RUB', 'Аренда', 'DAY_OF_MONTH', 1, NULL, '2026-10-01', NULL)
            """.trimIndent(),
        )
        db.query("SELECT kind, day_of_month, next_run_on FROM recurrence WHERE id = 'r1'").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals("EXPENSE", c.getString(0))
            assertEquals(1, c.getInt(1))
            assertEquals("2026-10-01", c.getString(2))
        }
        db.close()
    }

    // Доработка после R6 — миграция v5 → v6 наполняет ПУСТОЙ список категорий типовым набором.
    @Test
    fun migration5to6SeedsDefaultCategoriesWhenEmpty() {
        helper.createDatabase(testDbName, 5).close()

        val db = helper.runMigrationsAndValidate(testDbName, 6, true, AppDatabase.MIGRATION_5_6)

        db.query("SELECT COUNT(*) FROM category").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals(com.corriente.data.seed.DEFAULT_CATEGORIES.size, c.getInt(0))
        }
        db.query("SELECT COUNT(*) FROM category WHERE kind = 'INCOME'").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals(
                com.corriente.data.seed.DEFAULT_CATEGORIES.count {
                    it.kind == com.corriente.data.db.entity.CategoryKind.INCOME
                },
                c.getInt(0),
            )
        }
        db.close()
    }

    // Миграция v5 → v6 НЕ трогает список категорий, если пользователь уже что-то в нём завёл.
    @Test
    fun migration5to6KeepsUserCategoriesUntouched() {
        helper.createDatabase(testDbName, 5).apply {
            execSQL(
                """
                INSERT INTO category(id, name, kind, parent_id, color, origin, display_order, is_archived)
                VALUES ('u1', 'Моя категория', 'EXPENSE', NULL, 0, 'USER', 0, 0)
                """.trimIndent(),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDbName, 6, true, AppDatabase.MIGRATION_5_6)

        db.query("SELECT id FROM category").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals(1, c.count)
            assertEquals("u1", c.getString(0))
        }
        db.close()
    }

    // A1.10 — миграция v6 → v7: индекс txn_fts пересоздан с unicode61 и перестроен; заметки, введённые до
    // миграции, находятся без учёта регистра, триггеры продолжают работать.
    @Test
    fun migration6to7RebuildsFtsWithUnicode61() {
        helper.createDatabase(testDbName, 6).apply {
            execSQL(
                "INSERT INTO currency(code, minor_units, display_scale, symbol, is_active, display_order) VALUES ('RUB', 2, 2, '₽', 1, 0)",
            )
            execSQL(
                """
                INSERT INTO account(id, name, currency_code, kind, opening_balance_minor, color, display_order, is_archived, include_in_total)
                VALUES ('a1', 'Нал', 'RUB', 'CASH', 0, 0, 0, 0, 1)
                """.trimIndent(),
            )
            execSQL(
                """
                INSERT INTO txn(id, kind, date, created_at, updated_at, account_id, amount_minor, currency_code, note)
                VALUES ('t1', 'EXPENSE', '2026-01-01', 0, 0, 'a1', 100, 'RUB', 'Кофе с молоком')
                """.trimIndent(),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDbName, 7, true, AppDatabase.MIGRATION_6_7)

        db.query("SELECT docid FROM txn_fts WHERE txn_fts MATCH 'кофе*'").use { c ->
            assertEquals(true, c.moveToFirst())
        }
        // триггер синхронизации жив: новая операция сразу индексируется
        db.execSQL(
            """
            INSERT INTO txn(id, kind, date, created_at, updated_at, account_id, amount_minor, currency_code, note)
            VALUES ('t2', 'EXPENSE', '2026-01-02', 0, 0, 'a1', 100, 'RUB', 'ЧАЙ')
            """.trimIndent(),
        )
        db.query("SELECT COUNT(*) FROM txn_fts WHERE txn_fts MATCH 'чай*'").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals(1, c.getInt(0))
        }
        db.close()
    }

    @Test
    fun migration8to9KeepsDataAndAllowsAdjustment() {
        helper.createDatabase(testDbName, 8).apply {
            execSQL("INSERT INTO currency(code, minor_units, display_scale, symbol, is_active, display_order) VALUES ('RUB', 2, 2, '₽', 1, 0)")
            execSQL(
                """
                INSERT INTO account(id, name, currency_code, kind, opening_balance_minor, color, display_order, is_archived, include_in_total)
                VALUES ('a1', 'Нал', 'RUB', 'CASH', 0, 0, 0, 0, 1)
                """.trimIndent(),
            )
            close()
        }
        val db = helper.runMigrationsAndValidate(testDbName, 9, true, AppDatabase.MIGRATION_8_9)
        db.execSQL(
            """
            INSERT INTO txn(id, kind, date, created_at, updated_at, account_id, amount_minor, currency_code)
            VALUES ('adj', 'ADJUSTMENT', '2026-01-02', 0, 0, 'a1', -500, 'RUB')
            """.trimIndent(),
        )
        db.query("SELECT amount_minor FROM txn WHERE id = 'adj'").use { c -> c.moveToFirst(); assertEquals(-500L, c.getLong(0)) }
        db.close()
    }

    // Ревизия 22.12, №4: время правки в очереди выгрузки; ждавшее выгрузки и версии строк на месте.
    @Test
    fun migration9to10KeepsPendingChangesAndRecordsEditTime() {
        helper.createDatabase(testDbName, 9).apply {
            com.corriente.data.sync.SyncTriggers.createStatements(withTime = false).forEach(::execSQL)
            execSQL("INSERT INTO sync_state(id, enabled, applying) VALUES (1, 1, 0)")
            execSQL("INSERT INTO currency(code, minor_units, display_scale, symbol, is_active, display_order) VALUES ('RUB', 2, 2, '₽', 1, 0)")
            execSQL("INSERT INTO sync_row_meta(table_name, pk, hlc, deleted) VALUES ('txn', 't', '1700000000000-000000-x', 1)")
            close()
        }
        val db = helper.runMigrationsAndValidate(testDbName, 10, true, AppDatabase.MIGRATION_9_10)
        db.execSQL("INSERT INTO currency(code, minor_units, display_scale, symbol, is_active, display_order) VALUES ('USD', 2, 2, '$', 1, 0)")
        db.execSQL("UPDATE currency SET symbol = 'US$' WHERE code = 'USD'")
        db.query("SELECT pk, changed_at FROM sync_outbox ORDER BY pk").use { c ->
            assertEquals(2, c.count)
            c.moveToFirst()
            assertEquals("RUB", c.getString(0))
            assertEquals(com.corriente.data.sync.SyncOutboxEntity.NOW, c.getLong(1))
            c.moveToNext()
            assertEquals(true, kotlin.math.abs(System.currentTimeMillis() - c.getLong(1)) < 60_000)
        }
        db.query("SELECT COUNT(*) FROM sync_row_meta").use { c -> c.moveToFirst(); assertEquals(1, c.getInt(0)) }
        db.close()
    }

    // S1 синхронизации: служебные таблицы + триггеры; пока sync_state пуст, триггеры ничего не пишут.
    @Test
    fun migration7to8AddsSyncTablesAndSilentTriggers() {
        helper.createDatabase(testDbName, 7).apply {
            execSQL("INSERT INTO currency(code, minor_units, display_scale, symbol, is_active, display_order) VALUES ('RUB', 2, 2, '₽', 1, 0)")
            execSQL(
                """
                INSERT INTO account(id, name, currency_code, kind, opening_balance_minor, color, display_order, is_archived, include_in_total)
                VALUES ('a1', 'Нал', 'RUB', 'CASH', 0, 0, 0, 0, 1)
                """.trimIndent(),
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(testDbName, 8, true, AppDatabase.MIGRATION_7_8)

        db.query("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND substr(name, 1, 5) = 'sync_'").use { c ->
            c.moveToFirst()
            assertEquals(com.corriente.data.sync.SyncTriggers.TABLES.size * 3, c.getInt(0))
        }
        val insertTxn = { id: String ->
            db.execSQL(
                """
                INSERT INTO txn(id, kind, date, created_at, updated_at, account_id, amount_minor, currency_code)
                VALUES ('$id', 'EXPENSE', '2026-01-02', 0, 0, 'a1', 100, 'RUB')
                """.trimIndent(),
            )
        }
        insertTxn("t1")
        db.query("SELECT COUNT(*) FROM sync_outbox").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }

        db.execSQL("INSERT INTO sync_state(id, enabled, applying) VALUES (1, 1, 0)")
        insertTxn("t2")
        db.query("SELECT table_name, pk FROM sync_outbox").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals("txn", c.getString(0))
            assertEquals("t2", c.getString(1))
            assertEquals(false, c.moveToNext())
        }
        db.close()
    }

    // A1.11: вся цепочка 1 → текущая, затем открытие настоящим Room.databaseBuilder — только он при
    // открытии сверяет схему со скомпилированной моделью сущностей (MigrationTestHelper сверяет с
    // JSON-файлами, которые для v3–v5 написаны вручную).
    @Test
    fun migrateAll_thenOpenWithRoom(): Unit = kotlinx.coroutines.runBlocking {
        helper.createDatabase(testDbName, 1).close()

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = androidx.room.Room.databaseBuilder(context, AppDatabase::class.java, testDbName)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        try {
            db.openHelper.writableDatabase // бросит IllegalStateException при расхождении схемы
            db.currencyDao().observeAll().first()
            db.accountDao().observeAll().first()
            db.categoryDao().observeAll().first()
            db.txnDao().observeAll().first()
            db.txnDao().search("a*", listOf("acc"), listOf("cat")).first()
            db.importBatchDao().getAll()
            db.importAliasDao().getForApp("MONEFY", com.corriente.data.db.entity.ImportAliasKind.CATEGORY)
            db.appSettingDao().getAll()
            db.budgetDao().getAll()
            db.recurrenceDao().getAll()
            db.syncDao().state()
            db.syncDao().outbox()
        } finally {
            db.close()
        }
    }
}
