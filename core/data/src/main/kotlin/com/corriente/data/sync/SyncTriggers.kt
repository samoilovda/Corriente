package com.corriente.data.sync

import com.corriente.data.backup.BackupRepository

/**
 * Захват изменений триггерами SQLite (docs/SYNC_DESIGN.md §2): любая запись в синхронизируемую таблицу — ввод,
 * импорт, слияние, откат батча, повторяющиеся платежи, виджет — кладёт `(таблица, ключ)` в `sync_outbox`.
 * Триггеры срабатывают только при `sync_state.enabled = 1 AND applying = 0`.
 *
 * В теле триггера нет `OR REPLACE`: правило конфликта внешнего запроса (Room пишет `UPDATE OR ABORT`, `INSERT OR ABORT`)
 * перекрывает правило внутри триггера, и повторная правка строки до выгрузки падала бы на ключе `sync_outbox`.
 * Поэтому вставка — только если записи ещё нет.
 *
 * Время правки (`changed_at`) — по часам устройства, но не раньше уже увиденных чужих версий (`sync.hlc`).
 * Сдвиг даты повторяющегося платежа самим приложением — служебная правка: она не должна победить правку или удаление
 * правила на другом устройстве.
 *
 * Список таблиц меняется только вместе с миграцией схемы: триггеры создаются миграцией (и при создании файла БД),
 * а `IF NOT EXISTS` не пересоздаёт существующий триггер с другим телом.
 */
object SyncTriggers {

    /** Синхронизируемая таблица и SQL-выражение её ключа (для `NEW.`/`OLD.`). */
    data class Table(val name: String, val pkExpr: (row: String) -> String, val extraWhen: (row: String) -> String = { "1" })

    /** Разделитель частей составного ключа — управляющий символ, которого нет в данных. */
    const val PK_SEPARATOR = '\u001F'

    val TABLES: List<Table> = listOf(
        Table("currency", { "$it.code" }),
        Table("account", { "$it.id" }),
        Table("category", { "$it.id" }),
        Table("txn", { "$it.id" }),
        Table("budget", { "$it.id" }),
        Table("recurrence", { "$it.id" }),
        Table("import_batch", { "$it.id" }),
        Table("import_alias", { "$it.source_app || char(31) || $it.kind || char(31) || $it.source_value" }),
        Table("category_redirect", { "$it.from_id" }),
        // Привязанные к устройству настройки (замок, папка автобэкапа, sync.*) не уезжают на другие устройства.
        Table("app_setting", { "$it.key" }, { row ->
            BackupRepository.DEVICE_BOUND_PREFIXES.joinToString(" AND ") { "substr($row.key, 1, ${it.length}) <> '$it'" }
        }),
    )

    private const val ACTIVE = "(SELECT enabled = 1 AND applying = 0 FROM sync_state WHERE id = 1)"

    /** Мс с начала эпохи целыми числами: секунды и доли из одного и того же `now` запроса. */
    private const val CLOCK =
        "MAX(CAST(strftime('%s', 'now') AS INTEGER) * 1000 + CAST(substr(strftime('%f', 'now'), 4) AS INTEGER), " +
            "COALESCE((SELECT CAST(substr(value, 1, 13) AS INTEGER) FROM app_setting WHERE `key` = 'sync.hlc'), 0))"

    private val RECURRENCE_USER_COLUMNS = listOf(
        "kind", "account_id", "category_id", "amount_minor", "currency_code", "note", "rule_type", "day_of_month", "interval_days",
    )

    private fun changedAt(table: String, op: String): String =
        if (table == "recurrence" && op == "UPDATE") {
            "CASE WHEN ${RECURRENCE_USER_COLUMNS.joinToString(" AND ") { "OLD.$it IS NEW.$it" }} " +
                "THEN ${SyncOutboxEntity.OLDEST} ELSE $CLOCK END"
        } else {
            CLOCK
        }

    /** [withTime] = false — триггеры схемы 8–9, где `sync_outbox` ещё без `changed_at` (миграция 7 → 8). */
    fun createStatements(withTime: Boolean = true): List<String> = TABLES.flatMap { t ->
        listOf(
            Triple("INSERT", "NEW", "AFTER INSERT"),
            Triple("UPDATE", "NEW", "AFTER UPDATE"),
            Triple("DELETE", "OLD", "AFTER DELETE"),
        ).map { (op, row, timing) ->
            val time = changedAt(t.name, op)
            val touch =
                "UPDATE sync_outbox SET changed_at = MAX(changed_at, $time) WHERE table_name = '${t.name}' AND pk = ${t.pkExpr(row)};"
            """
            CREATE TRIGGER IF NOT EXISTS `sync_${t.name}_${op.lowercase()}` $timing ON `${t.name}`
            WHEN $ACTIVE AND (${t.extraWhen(row)})
            BEGIN
            ${if (withTime) touch else ""}
            INSERT INTO sync_outbox(table_name, pk${if (withTime) ", changed_at" else ""})
            SELECT '${t.name}', ${t.pkExpr(row)}${if (withTime) ", $time" else ""}
            WHERE NOT EXISTS (SELECT 1 FROM sync_outbox WHERE table_name = '${t.name}' AND pk = ${t.pkExpr(row)});
            END
            """.trimIndent()
        }
    }

    /** Схема 9 → 10: время правки в `sync_outbox` и триггеры, которые его пишут. Один SQL для Android и десктопа. */
    fun migrate9to10(exec: (String) -> Unit) {
        TABLES.forEach { t -> listOf("insert", "update", "delete").forEach { exec("DROP TRIGGER IF EXISTS `sync_${t.name}_$it`") } }
        exec("ALTER TABLE `sync_outbox` ADD COLUMN `changed_at` INTEGER NOT NULL DEFAULT ${SyncOutboxEntity.NOW}")
        create(exec)
    }

    /** [exec] — выполнить SQL: `SupportSQLiteDatabase::execSQL` в миграциях Android, соединение драйвера на десктопе. */
    fun create(exec: (String) -> Unit) = createStatements().forEach(exec)
}
