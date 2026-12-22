package com.corriente.data.sync

import com.corriente.data.db.writeTransaction
import com.corriente.data.backup.BackupProblem
import com.corriente.data.backup.BackupRepository
import com.corriente.data.db.AppDatabase
import com.corriente.data.db.entity.AppSettingEntity
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.util.UUID

/** После применения чужих изменений БД не прошла проверку целостности — всё применение откатано. */
class SyncIntegrityException(val problems: List<BackupProblem>) :
    IllegalStateException("Sync would break data integrity: ${problems.take(5)}")

/**
 * Движок синхронизации (docs/SYNC_DESIGN.md §2–§4): выгружает локальные изменения из `sync_outbox` в свой файл папки,
 * применяет чужие файлы по LWW (версия строки — [Hlc]) с правилами §4, проверяет целостность.
 *
 * Применение — одной транзакцией: либо всё, либо ничего (как восстановление бэкапа). Пока применяются чужие
 * изменения, `sync_state.applying = 1` — триггеры не возвращают их в outbox.
 */
class SyncEngine(
    private val db: AppDatabase,
    private val folder: SyncFolder,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Result(
        val exported: Int = 0,
        val applied: Int = 0,
        /** Ждут строк, на которые ссылаются (придут следующим обменом). */
        val deferred: Int = 0,
        /** Отклонены правилами §4 (удаление используемой строки, смена валюты счёта с операциями) — переразосланы. */
        val refused: Int = 0,
        /** Устройства, чьи файлы новее схемы этого приложения: нужно обновить приложение здесь. */
        val newerSchemaDevices: List<String> = emptyList(),
        /** Сколько своих пачек удалила автоматическая очистка папки (S5), 0 — не запускалась. */
        val cleanedFiles: Int = 0,
    )

    /** Итог очистки папки (S5, docs/SYNC_DESIGN.md §7). */
    data class CleanupResult(val deletedFiles: Int = 0)

    private val dao = db.syncDao()
    private val settings = db.appSettingDao()
    private val sql = SqlRunner(db)

    suspend fun isEnabled(): Boolean = dao.state()?.enabled == true

    suspend fun deviceId(): String? = settings.get(KEY_DEVICE_ID)

    suspend fun isPrimary(): Boolean = settings.get(KEY_PRIMARY) == "true"

    /**
     * Включает синхронизацию. [primary] — основное устройство (§10): его строки — точка отсчёта. [baseline] — выложить и
     * всё своё содержимое (устройство, с которого синхронизация начинается, или «Объединить»); без него выкладывается
     * только то, что пользователь мог завести сам до подключения (§6).
     *
     * Версии уже известных строк не меняются никогда: повторное включение не должно перекрыть более новые чужие правки.
     */
    suspend fun enable(name: String, primary: Boolean, baseline: Boolean) = db.writeTransaction {
        // На паузе триггеры работают. Сборки до паузы выключали и их: что меняли без обмена, узнать нельзя.
        val captured = isEnabled() || settings.get(KEY_PAUSED) != null
        val known = sql.exists("SELECT 1 FROM sync_row_meta LIMIT 1")
        settings.delete(KEY_PAUSED)
        // Карточка прежнего id ещё 90 дней удерживала бы очистку у остальных.
        retiredIds().forEach { folder.delete(SyncPaths.device(it)) }
        settings.delete(KEY_RETIRED_IDS)
        settings.delete(KEY_RESTORED)
        val me = settings.get(KEY_DEVICE_ID)
        // Нет нашей карточки — папку сменили или пересоздали: журнал в ней начинается с нуля.
        val anotherFolder = known && me != null && folder.read(SyncPaths.device(me)) == null
        if (anotherFolder) forgetJournal()
        if (me == null || anotherFolder) set(KEY_DEVICE_ID, UUID.randomUUID().toString())
        set(KEY_DEVICE_NAME, name)
        set(KEY_PRIMARY, primary.toString())
        if (!primary && (!known || anotherFolder)) set(KEY_JOINING, "true")
        dao.setState(SyncStateEntity(enabled = true))
        when {
            !captured -> enqueueKnown(SyncOutboxEntity.OLDEST)
            anotherFolder -> enqueueKnown(SyncOutboxEntity.KNOWN)
        }
        enqueueUnversioned(primary, everything = primary || baseline)
    }

    /** Прежние id этого устройства — до возврата к копии БД. Их карточки в папке — не другие устройства. */
    private suspend fun retiredIds(): List<String> = settings.get(KEY_RETIRED_IDS).orEmpty().split(',').filter { it.isNotEmpty() }

    /** Что этот идентификатор устройства успел написать и прочитать в общей папке. Версии строк остаются. */
    private suspend fun forgetJournal() = sql.exec(
        "DELETE FROM app_setting WHERE `key` GLOB ? OR `key` GLOB ? OR `key` IN (?, ?, ?, ?, ?)",
        "$CURSOR_PREFIX*", "$RECEIVED_PREFIX*", KEY_SEQ, KEY_SEQ_OPEN, KEY_SNAPSHOT_SEQ, KEY_CARD_AT, KEY_CLEANUP_AT,
    )

    suspend fun disable() {
        if (isEnabled()) set(KEY_PAUSED, "true")
    }

    /** Карточки всех устройств из папки (включая это) — для экрана «Синхронизация». */
    fun devices(): List<DeviceInfo> =
        folder.list(SyncPaths.DEVICES).filter { it.endsWith(".json") && !it.startsWith(".") }.mapNotNull { name ->
            folder.read("${SyncPaths.DEVICES}/$name")
                ?.let { runCatching { syncJson.decodeFromString(DeviceInfo.serializer(), it.decodeToString()) }.getOrNull() }
        }

    /** Основное устройство в папке, кроме этого устройства. */
    suspend fun otherPrimary(): DeviceInfo? {
        val me = deviceId()
        val retired = retiredIds()
        return devices().firstOrNull { it.primary && it.deviceId != me && it.deviceId !in retired }
    }

    /**
     * Подключение устройства «с заменой данных» (§6): локальные данные удаляются, журнал читается заново с новым id.
     * Валюты и пользовательские настройки сохраняются. Перед вызовом — копия БД (`PreMigrationBackup`). Синхронизация
     * в этот момент должна быть выключена, иначе удаления разошлись бы по устройствам.
     */
    suspend fun wipeLocalData() = db.writeTransaction {
        check(!isEnabled()) { "disable sync before wiping local data" }
        dao.setState(SyncStateEntity(enabled = false))
        settings.delete(KEY_PAUSED)
        listOf(
            "DELETE FROM txn", "DELETE FROM budget", "DELETE FROM recurrence", "DELETE FROM import_alias",
            "DELETE FROM category_redirect", "DELETE FROM category WHERE parent_id IS NOT NULL", "DELETE FROM category",
            "DELETE FROM account", "DELETE FROM import_batch", "DELETE FROM sync_row_meta", "DELETE FROM sync_deferred",
            "DELETE FROM sync_outbox",
        ).forEach { sql.exec(it) }
        forgetJournal()
        set(KEY_REPLACING, "true")
        // У других устройств мог остаться курсор для старого id: они пропустили бы пачки с повторными номерами.
        set(KEY_DEVICE_ID, UUID.randomUUID().toString())
    }

    /** Есть ли на устройстве свои данные (счета/операции) — от этого зависит вопрос при подключении (§6). */
    suspend fun hasLocalData(): Boolean =
        sql.query("SELECT (SELECT COUNT(*) FROM account) + (SELECT COUNT(*) FROM txn)") { it.getLong(0) }.single() > 0

    /** Один обмен: выгрузить своё, применить чужое. */
    suspend fun sync(): Result {
        check(isEnabled()) { "sync is not enabled" }
        closeJournalGaps()
        db.writeTransaction { enqueueUnversionedRefs() }
        var exported = exportStep()
        var applied: Result? = null
        for (attempt in 1..IMPORT_ATTEMPTS) {
            // Применять чужое можно только при пустом outbox: своя правка, сделанная после выгрузки, должна сперва
            // получить версию, иначе её сравнили бы с чужой по старой версии строки. Внутри транзакции записи никто больше
            // не пишет — проверка и применение атомарны; правка «между» — ещё одна выгрузка и повтор.
            applied = db.writeTransaction { if (attempt < IMPORT_ATTEMPTS && dao.outbox().isNotEmpty()) null else import() }
            if (applied != null) break
            exported += exportStep()
        }
        // W4: производные правки применения (перенос по перенаправлению, разрешение одноимённых, переразосланные строки)
        // выгружаются сразу — с версией момента, когда они сделаны. Иначе версию они получили бы только при следующем
        // обмене и перекрыли бы более новые правки других устройств, сделанные в промежутке.
        db.writeTransaction { finishJoin() }
        exported += exportStep()
        val result = requireNotNull(applied).copy(exported = exported)
        // S5: карточка устройства «живая», даже если ничего не менялось, — иначе простаивающее устройство через 90 дней
        // сочли бы пропавшим. Раз в сутки — автоматическая очистка, если своих пачек накопилось много.
        db.writeTransaction { heartbeat() }
        val cleaned = if (cleanupDue()) db.writeTransaction { cleanupNow() }.deletedFiles else 0
        return result.copy(cleanedFiles = cleaned)
    }

    /**
     * Очистка папки по кнопке (S5): сначала обычный обмен, затем — снимок этого устройства и удаление его пачек, которые
     * уже применили все остальные (кроме не появлявшихся больше 90 дней). Надгробия остаются навсегда: они крошечные, а
     * устройство, вернувшееся через полгода, иначе не узнало бы об удалениях и своей правкой воскресило бы строку у всех.
     */
    suspend fun cleanup(): CleanupResult {
        sync()
        return db.writeTransaction { cleanupNow() }
    }

    private suspend fun cleanupDue(): Boolean {
        val me = deviceId() ?: return false
        val last = settings.get(KEY_CLEANUP_AT)?.toLongOrNull() ?: 0L
        if (now() - last < CLEANUP_INTERVAL_MS) return false
        return folder.list(SyncPaths.changesDir(me)).count { SyncPaths.seqOf(it) != null } > CLEANUP_FILE_THRESHOLD
    }

    private suspend fun heartbeat() {
        val me = deviceId() ?: return
        val last = settings.get(KEY_CARD_AT)?.toLongOrNull() ?: 0L
        if (now() - last >= HEARTBEAT_MS) writeDeviceInfo(me)
    }

    private suspend fun cleanupNow(): CleanupResult {
        val me = requireNotNull(deviceId())
        set(KEY_CLEANUP_AT, now().toString())
        val seq = settings.get(KEY_SEQ)?.toLongOrNull() ?: 0L

        var deleted = 0
        val mine = folder.list(SyncPaths.changesDir(me)).mapNotNull { name -> SyncPaths.seqOf(name)?.let { it to name } }
        val others = devices().filter { it.deviceId != me }
        if (others.isNotEmpty() && mine.isNotEmpty()) {
            // Пачку можно удалить, когда её применили все «живые» устройства; не появлявшиеся > 90 дней не блокируют.
            // Карточка без времени (старое приложение) считается живой. Нет ни одной живой — безопасно всё своё.
            val live = others.filter { it.updatedAt == 0L || now() - it.updatedAt <= STALE_MS }
            val safe = live.minOfOrNull { it.seen[me] ?: 0L } ?: seq
            val deletable = mine.filter { it.first <= safe }
            if (deletable.isNotEmpty()) {
                // Снимок — до удаления: кому пачек не хватит, тот подключится через него.
                val snapshot = SnapshotFile(schemaVersion = AppDatabase.DATA_VERSION, deviceId = me, seq = seq, changes = snapshotChanges())
                folder.write(SyncPaths.snapshot(me), syncJson.encodeToString(SnapshotFile.serializer(), snapshot).toByteArray())
                set(KEY_SNAPSHOT_SEQ, seq.toString())
                deletable.forEach { (_, name) -> folder.delete("${SyncPaths.changesDir(me)}/$name") }
                deleted = deletable.size
            }
        }

        writeDeviceInfo(me)
        return CleanupResult(deleted)
    }

    /** Всё состояние с версиями. Строки, ждущие выгрузки (`sync_outbox`), не входят — они уйдут обычной пачкой после [seq]. */
    private suspend fun snapshotChanges(): List<RowChange> {
        val pending = dao.outbox().map { it.tableName to it.pk }.toSet()
        val metas = sql.query("SELECT table_name, pk, hlc, deleted FROM sync_row_meta") {
            RowChange(it.getText(0), it.getText(1), it.getText(2), deleted = it.getLong(3) != 0L)
        }
        return metas.mapNotNull { m ->
            when {
                (m.table to m.pk) in pending -> null
                m.deleted -> m
                else -> readRow(m.table, m.pk)?.let { m.copy(row = it) }
            }
        }
    }

    // ---------------------------------------------------------------- выгрузка

    /**
     * W5: выгрузка в две транзакции. Номер пачки сначала фиксируется в БД (своя транзакция), потом пишется файл. Если
     * вторая транзакция откатится уже после записи файла (ошибка, процесс убит), номер всё равно занят: следующая
     * выгрузка возьмёт новый, а не перезапишет файл, который другие устройства, возможно, уже применили. Номер, на который
     * файл так и не записался, заполняет [closeJournalGaps]: получатели подтверждают только непрерывный журнал.
     */
    private suspend fun exportStep(): Int {
        val seq = db.writeTransaction {
            if (dao.outbox().isEmpty()) {
                null
            } else {
                ((settings.get(KEY_SEQ)?.toLongOrNull() ?: 0L) + 1).also {
                    set(KEY_SEQ, it.toString())
                    set(KEY_SEQ_OPEN, it.toString())
                }
            }
        } ?: return 0
        return db.writeTransaction { export(seq) }
    }

    private suspend fun export(seq: Long): Int {
        val pending = dao.outbox()
        if (pending.isEmpty()) return 0
        val me = requireNotNull(deviceId())
        var clock = loadClock(me)
        val changes = pending.map { item ->
            clock = clock.tick(now())
            val row = readRow(item.tableName, item.pk)
            val hlc = version(item, deleted = row == null, clock).encode()
            dao.setMeta(SyncRowMetaEntity(item.tableName, item.pk, hlc, deleted = row == null))
            RowChange(item.tableName, item.pk, hlc, deleted = row == null, row = row)
        }
        val file = ChangeFile(schemaVersion = AppDatabase.DATA_VERSION, deviceId = me, seq = seq, changes = changes)
        folder.write(SyncPaths.changeFile(me, seq), syncJson.encodeToString(ChangeFile.serializer(), file).toByteArray())
        saveClock(clock)
        pending.forEach { dao.removeFromOutbox(it.tableName, it.pk) }
        settings.delete(KEY_SEQ_OPEN)
        writeDeviceInfo(me)
        return changes.size
    }

    /**
     * Свой журнал в папке обязан быть непрерывным: иначе получатели держат курсор перед пропуском, «Заменить» отказывает, а
     * очистка стоит. Номер, занятый неудачной выгрузкой, получает пустую пачку — её правки ещё в outbox. Если файла нет по
     * другой причине (пропуск от прежней сборки, файл удалили из папки), что в нём было, неизвестно: вдобавок
     * выкладываем все известные строки под их прежними версиями.
     */
    private suspend fun closeJournalGaps() {
        val me = requireNotNull(deviceId())
        val last = settings.get(KEY_SEQ)?.toLongOrNull() ?: return
        val present = folder.list(SyncPaths.changesDir(me)).mapNotNull(SyncPaths::seqOf).toSet()
        settings.get(KEY_SEQ_OPEN)?.toLongOrNull()?.let { open ->
            if (open !in present || readBatch(me, open) == null) writeEmptyBatch(me, open)
            settings.delete(KEY_SEQ_OPEN)
            return closeJournalGaps()
        }
        if ((1..last).all { it in present }) return
        val cleanedUpTo = snapshotSeq(me)
        val missing = (cleanedUpTo + 1..last).filter { it !in present }
        if (missing.isEmpty()) return
        db.writeTransaction { enqueueKnown(SyncOutboxEntity.KNOWN) }
        missing.forEach { writeEmptyBatch(me, it) }
    }

    /** По какой номер свои пачки заменяет снимок (очистка их удалила); 0 — снимка нет. */
    private suspend fun snapshotSeq(me: String): Long {
        if (SyncPaths.snapshot(me).substringAfter('/') !in folder.list(SyncPaths.SNAPSHOTS)) return 0
        settings.get(KEY_SNAPSHOT_SEQ)?.toLongOrNull()?.let { return it }
        return (readSnapshot(me)?.seq ?: 0).also { set(KEY_SNAPSHOT_SEQ, it.toString()) }
    }

    private fun writeEmptyBatch(me: String, seq: Long) {
        val file = ChangeFile(schemaVersion = AppDatabase.DATA_VERSION, deviceId = me, seq = seq, changes = emptyList())
        folder.write(SyncPaths.changeFile(me, seq), syncJson.encodeToString(ChangeFile.serializer(), file).toByteArray())
    }

    /** Пачка [seq] устройства [device]; null — файла нет, он недописан или не тот. */
    private fun readBatch(device: String, seq: Long, name: String = SyncPaths.changeFile(device, seq).substringAfterLast('/')): ChangeFile? =
        folder.read("${SyncPaths.changesDir(device)}/$name")
            ?.let { runCatching { syncJson.decodeFromString(ChangeFile.serializer(), it.decodeToString()) }.getOrNull() }
            ?.takeIf { it.deviceId == device && it.seq == seq }

    /**
     * Версия выгружаемой строки: время самой правки ([SyncOutboxEntity.changedAt]), а не обмена, — правка, пролежавшая
     * неделю без связи, не должна победить чужую вчерашнюю. Но всегда новее той версии строки, которую здесь видели.
     */
    private suspend fun version(item: SyncOutboxEntity, deleted: Boolean, clock: Hlc): Hlc {
        val meta = dao.meta(item.tableName, item.pk)
        val seen = meta?.let { Hlc.decode(it.hlc) }
        if (seen != null && item.changedAt == SyncOutboxEntity.KNOWN && meta.deleted == deleted) return seen
        val own = if (item.changedAt >= clock.wallMs) clock else Hlc(maxOf(item.changedAt, 0L), 0, clock.deviceId)
        return if (seen == null || own > seen) own else seen.next(clock.deviceId)
    }

    /** Строки с уже известной версией (и надгробия) — ещё раз в outbox; уже ждущие выгрузки правки не трогаем. */
    private suspend fun enqueueKnown(changedAt: Long) = sql.exec(
        "INSERT OR IGNORE INTO sync_outbox(table_name, pk, changed_at) SELECT table_name, pk, ? FROM sync_row_meta", changedAt,
    )

    /**
     * Строки без версии — данные, появившиеся до включения. У основного устройства они получают версию этого момента, у
     * остальных — самую старую: для строки, которая в папке уже есть (типовая категория, валюта, настройка), чужая версия
     * главнее. Неиспользуемые типовые категории подключающееся устройство не выкладывает вовсе ([finishJoin]).
     */
    private suspend fun enqueueUnversioned(primary: Boolean, everything: Boolean) {
        SyncTriggers.TABLES.filter { everything || it.name !in setOf("currency", "app_setting") }.forEach { t ->
            val pk = t.pkExpr(t.name)
            val skip = if (t.name == "category" && !primary) " AND NOT ($UNUSED_SEED_CATEGORY)" else ""
            sql.exec(
                "INSERT OR IGNORE INTO sync_outbox(table_name, pk, changed_at) SELECT '${t.name}', $pk, ? FROM `${t.name}` " +
                    "WHERE ${t.extraWhen(t.name)} AND NOT EXISTS ($HAS_META AND m.table_name = '${t.name}' AND m.pk = $pk)$skip",
                if (primary) SyncOutboxEntity.NOW else SyncOutboxEntity.OLDEST,
            )
        }
    }

    /** Строка, на которую ссылаются, обязана быть в журнале: иначе у других устройств ссылка ждала бы её вечно. */
    private suspend fun enqueueUnversionedRefs() = REFS.forEach { (table, refs) ->
        refs.forEach { (column, target) ->
            sql.exec(
                "INSERT OR IGNORE INTO sync_outbox(table_name, pk, changed_at) SELECT DISTINCT '${target.first}', t.`$column`, ? " +
                    "FROM `$table` t WHERE t.`$column` IS NOT NULL " +
                    "AND NOT EXISTS ($HAS_META AND m.table_name = '${target.first}' AND m.pk = t.`$column`)",
                SyncOutboxEntity.OLDEST,
            )
        }
    }

    /**
     * Конец подключения: категории других устройств пришли — своих неиспользуемых типовых, которых в журнале нет (их
     * удалили до начала синхронизации), здесь быть не должно. Удаление местное: другим сообщать не о чем.
     */
    private suspend fun finishJoin() {
        if (settings.get(KEY_JOINING) == null) return
        val received = sql.exists(
            "SELECT 1 FROM sync_row_meta WHERE table_name = 'category' AND deleted = 0 AND substr(hlc, ?) <> ? LIMIT 1",
            Hlc.DEVICE_ID_AT, requireNotNull(deviceId()),
        )
        if (!received) return
        dao.setState(SyncStateEntity(enabled = true, applying = true))
        sql.exec(
            "DELETE FROM category WHERE $UNUSED_SEED_CATEGORY " +
                "AND NOT EXISTS ($HAS_META AND m.table_name = 'category' AND m.pk = category.id) " +
                "AND NOT EXISTS (SELECT 1 FROM sync_outbox o WHERE o.table_name = 'category' AND o.pk = category.id)",
        )
        dao.setState(SyncStateEntity(enabled = true, applying = false))
        settings.delete(KEY_JOINING)
    }

    // ---------------------------------------------------------------- применение

    private class Counters {
        var applied = 0
        var deferred = 0
        var refused = 0
    }

    private suspend fun import(): Result {
        val me = requireNotNull(deviceId())
        val incoming = mutableListOf<RowChange>()
        val newerSchema = mutableListOf<String>()
        val cursors = mutableMapOf<String, Long>()
        val replacing = settings.get(KEY_REPLACING) != null
        // При замене пропуск, битый файл или отложенная ссылка оставили бы вместо местной БД неполные данные.
        val advertised = if (replacing) devices().associate { it.deviceId to it.lastSeq } else emptyMap()
        val snapshots = folder.list(SyncPaths.SNAPSHOTS).filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }
        val sources = folder.list(SyncPaths.CHANGES) + snapshots + advertised.keys
        for (device in sources.distinct().sorted()) {
            // Служебное чужих программ (`.stfolder` Syncthing, `.DS_Store` macOS) — не устройства.
            if (device == me || device.startsWith(".")) continue
            val cursor = settings.get(cursorKey(device))?.toLongOrNull() ?: 0L
            // При пропуске номера (в том числе после резервирования без записи) следующие
            // пачки применяем сразу, но подтверждаем их только после заполнения пропуска.
            val receivedKey = "$RECEIVED_PREFIX$device"
            val previous = settings.get(receivedKey)
            val received = previous.orEmpty().split(',').mapNotNull { it.toLongOrNull() }.toMutableSet()
            var last = cursor
            val all = folder.list(SyncPaths.changesDir(device))
                .mapNotNull { name -> SyncPaths.seqOf(name)?.let { it to name } }
                .sortedBy { it.first }
            // S5: первых нужных пачек уже нет (устройство их убрало при очистке) — сначала снимок этого устройства.
            if (device in snapshots && (replacing || all.none { it.first == cursor + 1 })) {
                val snapshot = readSnapshot(device)?.takeIf { it.deviceId == device }
                if (replacing && snapshot == null) throw SyncIntegrityException(emptyList())
                if (snapshot != null && snapshot.seq > cursor) {
                    if (snapshot.schemaVersion > AppDatabase.DATA_VERSION || snapshot.formatVersion > ChangeFile.FORMAT_VERSION) {
                        newerSchema += device
                        continue
                    }
                    incoming += snapshot.changes
                    last = snapshot.seq
                    received.removeAll { it <= last }
                }
            }
            for ((seq, name) in all) {
                if (seq <= last || seq in received) continue
                // Битый/недописанный файл — дальше этого устройства пока не идём (порядок важен).
                val file = readBatch(device, seq, name)
                if (file == null) {
                    if (replacing) throw SyncIntegrityException(emptyList())
                    break
                }
                if (file.schemaVersion > AppDatabase.DATA_VERSION || file.formatVersion > ChangeFile.FORMAT_VERSION) {
                    newerSchema += device
                    break
                }
                incoming += file.changes
                received += seq
            }
            while (received.remove(last + 1)) last++
            if (replacing && (received.isNotEmpty() || last < (advertised[device] ?: 0L))) {
                throw SyncIntegrityException(emptyList())
            }
            val pending = received.takeIf { it.isNotEmpty() }?.joinToString(",")
            if (pending != previous) {
                if (pending == null) settings.delete(receivedKey) else set(receivedKey, pending)
            }
            if (last > cursor) cursors[device] = last
        }
        if (replacing && (incoming.isEmpty() || newerSchema.isNotEmpty())) throw SyncIntegrityException(emptyList())
        val deferredBefore = dao.deferred().mapNotNull {
            runCatching { syncJson.decodeFromString(RowChange.serializer(), it.payload) }.getOrNull()
        }
        if (incoming.isEmpty() && deferredBefore.isEmpty()) {
            cursors.forEach { (device, seq) -> set(cursorKey(device), seq.toString()) }
            return Result(newerSchemaDevices = newerSchema)
        }

        // Из нескольких версий одной строки (разные устройства/файлы/отложенные) — только самая новая.
        val latest = (deferredBefore + incoming)
            .groupBy { it.table to it.pk }
            .mapValues { (_, versions) -> versions.maxBy { Hlc.decode(it.hlc) } }
            .values
        var clock = loadClock(me)
        latest.forEach { change ->
            val remote = Hlc.decode(change.hlc)
            // Устройство с часами, ушедшими далеко вперёд, не должно утащить за собой часы всех остальных:
            // такая версия по-прежнему участвует в LWW, но свои часы по ней не двигаем.
            if (remote.wallMs <= now() + MAX_CLOCK_LEAD_MS) clock = clock.receive(remote, now())
        }
        saveClock(clock)

        val counters = Counters()
        dao.setState(SyncStateEntity(enabled = true, applying = true))
        sql.exec("PRAGMA defer_foreign_keys = ON")
        val redirects = dao.categoryRedirects().associate { it.fromId to it.intoId }.toMutableMap()

        // W4: удалённые перенаправления — раньше вставок: иначе пришедшие в той же пачке строки (категория, вернувшаяся
        // восстановлением бэкапа на другом устройстве, и её операции) были бы переписаны по уже отменённому перенаправлению.
        val redirectDeletes = latest.filter { it.deleted && it.table == "category_redirect" }
        redirectDeletes.forEach { change ->
            applyDelete(change, counters)
            if (readRow("category_redirect", change.pk) == null) redirects.remove(change.pk)
        }

        // Строки, на которые никто не ссылается, удаляются первыми, а категории пачки до записи отдают свои имена: иначе
        // пересозданная одноимённая категория или обмен именами выглядели бы как две одинаковые категории (§4).
        val (leafDeletes, otherDeletes) = latest.filter { it.deleted && it.table != "category_redirect" }
            .partition { it.table in LEAF_TABLES }
        leafDeletes.forEach { applyDelete(it, counters) }
        val releasedNames = releaseCategoryNames(latest.filter { it.table == "category" })

        val parents = latest.filter { it.table == "category" }.associate { it.pk to it.row.str("parent_id") }
        latest.filter { !it.deleted }
            .sortedWith(compareBy({ TABLE_ORDER.indexOf(it.table) }, { if (it.table == "category") depth(it.pk, parents) else 0 }))
            .forEach { applyUpsert(it, redirects, counters) }
        otherDeletes
            .sortedByDescending { TABLE_ORDER.indexOf(it.table) }
            .forEach { applyDelete(it, counters) }

        // Перенаправление могло прийти раньше, чем конечная категория, — доделываем слияние, когда цепочка уже целиком здесь.
        sweepRedirectedCategories(redirects)
        restoreCategoryNames(releasedNames, redirects)
        flattenCategories()
        // T3: перенаправление категории могло свести два уже существующих бюджета в один ключ — доводим до одного.
        dedupeBudgets()

        dao.setState(SyncStateEntity(enabled = true, applying = false))

        if (replacing && (counters.deferred != 0 || counters.applied == 0)) throw SyncIntegrityException(emptyList())
        val problems = BackupRepository.validate(BackupRepository(db).buildPayload())
        if (problems.isNotEmpty()) throw SyncIntegrityException(problems)

        cursors.forEach { (device, seq) -> set(cursorKey(device), seq.toString()) }
        writeDeviceInfo(me)
        if (replacing) settings.delete(KEY_REPLACING)
        return Result(
            applied = counters.applied,
            deferred = counters.deferred,
            refused = counters.refused,
            newerSchemaDevices = newerSchema,
        )
    }

    /**
     * Категории, которые пачка меняет или удаляет, на время применения получают заведомо свободное имя.
     * @return id → прежнее имя. Оставшиеся без нового имени возвращает [restoreCategoryNames].
     */
    private suspend fun releaseCategoryNames(changes: List<RowChange>): Map<String, String> = changes.mapNotNull { change ->
        if (!isNewer(change)) return@mapNotNull null
        val name = readRow("category", change.pk).str("name") ?: return@mapNotNull null
        sql.exec("UPDATE category SET name = ? WHERE id = ?", temporaryName(change.pk), change.pk)
        change.pk to name
    }.toMap()

    /**
     * Прежнее имя — категориям, которые пачка так и не переписала (удаление отклонено, правка отложена). Имя уже заняла
     * другая категория — это обычное совпадение имён: одна категория, побеждает меньший id.
     */
    private suspend fun restoreCategoryNames(released: Map<String, String>, redirects: MutableMap<String, String>) {
        for ((id, name) in released.toSortedMap()) {
            val row = readRow("category", id) ?: continue
            if (row.str("name") != temporaryName(id)) continue
            val other = sql.query(
                "SELECT id FROM category WHERE name = ? AND kind = ? AND id <> ?", name, row.str("kind"), id,
            ) { it.getText(0) }.firstOrNull()
            if (other == null) {
                sql.exec("UPDATE category SET name = ? WHERE id = ?", name, id)
                continue
            }
            val winner = minOf(id, other)
            val loser = maxOf(id, other)
            asLocalChange {
                repointCategory(loser, winner)
                sql.exec("DELETE FROM category WHERE id = ?", loser)
                if (winner == id) sql.exec("UPDATE category SET name = ? WHERE id = ?", name, id)
                sql.exec("INSERT OR REPLACE INTO category_redirect(from_id, into_id) VALUES (?, ?)", loser, winner)
            }
            redirects[loser] = winner
        }
    }

    private fun temporaryName(id: String) = "${SyncTriggers.PK_SEPARATOR}$id"

    /**
     * Одна степень вложенности (T0.4): встречные перемещения на разных устройствах дают X → Y → Z или цикл. У лишней
     * связи ребёнок поднимается наверх, каждый раз — с меньшим id: правило одинаковое на всех устройствах, а перемещений
     * внутрь оно не делает, поэтому устройства сходятся.
     */
    private suspend fun flattenCategories() {
        while (true) {
            val nested = sql.query(
                "SELECT c.id FROM category c JOIN category p ON p.id = c.parent_id WHERE p.parent_id IS NOT NULL ORDER BY c.id LIMIT 1",
            ) { it.getText(0) }.firstOrNull() ?: return
            asLocalChange { sql.exec("UPDATE category SET parent_id = NULL WHERE id = ?", nested) }
        }
    }

    /** Родитель из той же пачки применяется раньше ребёнка, даже если он сам временно вложен (см. [flattenCategories]). */
    private fun depth(id: String, parents: Map<String, String?>): Int {
        val path = mutableSetOf(id)
        var parent = parents[id]
        while (parent != null && path.add(parent)) parent = parents[parent]
        return path.size
    }

    private fun readSnapshot(device: String): SnapshotFile? =
        folder.read(SyncPaths.snapshot(device))
            ?.let { runCatching { syncJson.decodeFromString(SnapshotFile.serializer(), it.decodeToString()) }.getOrNull() }

    private suspend fun isNewer(change: RowChange): Boolean {
        val local = dao.meta(change.table, change.pk) ?: return true
        return Hlc.decode(change.hlc) > Hlc.decode(local.hlc)
    }

    private suspend fun applyUpsert(change: RowChange, redirects: MutableMap<String, String>, counters: Counters) {
        if (!isNewer(change)) {
            dao.removeDeferred(change.table, change.pk)
            return
        }
        if (change.table == "app_setting" && !BackupRepository.isSyncedSetting(change.pk)) return
        if (change.table !in TABLE_ORDER) return // таблица из более новой версии — не знаем её
        val row = rewriteRedirects(change.table, requireNotNull(change.row), redirects)

        // Перенаправление — служебная запись: хранится всегда, как пришло (его сводит LWW), и никогда не откладывается.
        if (hasMissingRefs(change.table, row)) {
            dao.setDeferred(SyncDeferredEntity(change.table, change.pk, change.hlc, syncJson.encodeToString(RowChange.serializer(), change)))
            counters.deferred++
            return
        }
        if (change.table == "account" && changesCurrencyOfUsedAccount(change.pk, row)) {
            // I-15/I-23: валюта счёта с операциями неизменна — оставляем свою и переразсылаем её более новой версией.
            dao.setMeta(SyncRowMetaEntity(change.table, change.pk, change.hlc, deleted = false))
            rebroadcast(change.table, change.pk)
            dao.removeDeferred(change.table, change.pk)
            counters.refused++
            return
        }
        if (change.table == "category" && resolveCategoryNameClash(change, row, redirects)) {
            dao.removeDeferred(change.table, change.pk)
            counters.applied++
            return
        }
        if (change.table == "budget" && resolveBudgetClash(change, row)) {
            dao.removeDeferred(change.table, change.pk)
            counters.applied++
            return
        }

        writeRow(change.table, change.pk, row)
        dao.setMeta(SyncRowMetaEntity(change.table, change.pk, change.hlc, deleted = false))
        dao.removeDeferred(change.table, change.pk)
        // Строку пришлось перенаправить в другую категорию — это уже наша правка: рассылаем её более новой версией,
        // иначе у автора и у нас осталась бы одна и та же операция в разных категориях (I-26).
        if (row != change.row) rebroadcast(change.table, change.pk)
        if (change.table == "category_redirect") {
            val from = row.str("from_id")!!
            redirects[from] = row.str("into_id")!!
            // Переносим операции, только если конечная категория цепочки здесь есть; иначе они остаются где были
            // (их правки и так сводит LWW), а перенаправление пригодится опоздавшим.
            val target = resolve(from, redirects)
            if (target != from && readRow("category", target) != null) {
                asLocalChange {
                    repointCategory(from, target)
                    deleteCategoryIfUnused(from)
                }
            }
        }
        counters.applied++
    }

    private suspend fun applyDelete(change: RowChange, counters: Counters) {
        if (!isNewer(change)) {
            dao.removeDeferred(change.table, change.pk)
            return
        }
        dao.removeDeferred(change.table, change.pk)
        if (readRow(change.table, change.pk) != null && isReferenced(change.table, change.pk)) {
            // Ссылка сильнее удаления (§4): на строку уже ссылаются — оставляем и переразсылаем её.
            dao.setMeta(SyncRowMetaEntity(change.table, change.pk, change.hlc, deleted = false))
            rebroadcast(change.table, change.pk)
            counters.refused++
            return
        }
        sql.exec("DELETE FROM `${change.table}` WHERE ${pkWhere(change.table)} = ?", change.pk)
        dao.setMeta(SyncRowMetaEntity(change.table, change.pk, change.hlc, deleted = true))
        counters.applied++
    }

    /**
     * Две разные категории с одним именем и видом (`ux_category_name_kind`): считаются одной, побеждает меньший id —
     * правило одинаковое на всех устройствах, поэтому все придут к одной категории. Проигравшая — перенаправление.
     * @return true — изменение обработано здесь.
     */
    private suspend fun resolveCategoryNameClash(change: RowChange, row: JsonObject, redirects: MutableMap<String, String>): Boolean {
        val other = sql.query(
            "SELECT id FROM category WHERE name = ? AND kind = ? AND id <> ?",
            row.str("name"), row.str("kind"), change.pk,
        ) { it.getText(0) }.firstOrNull() ?: return false

        val winner = minOf(other, change.pk)
        val loser = maxOf(other, change.pk)
        if (winner == change.pk) {
            // Чужая категория побеждает: свою переводим на неё и удаляем — это рассылается как обычные правки.
            asLocalChange {
                repointCategory(other, change.pk)
                sql.exec("DELETE FROM category WHERE id = ?", other)
            }
            // Родителем могла быть как раз поглощённая категория.
            val orphaned = row.str("parent_id") == other
            writeRow("category", change.pk, if (orphaned) JsonObject(row + ("parent_id" to JsonNull)) else row)
            dao.setMeta(SyncRowMetaEntity("category", change.pk, change.hlc, deleted = false))
            if (orphaned) rebroadcast("category", change.pk)
        } else {
            // Своя побеждает: чужую не вставляем; её операции переедут к нам по перенаправлению.
            // Надгробие под версией автора строки (у него она жива) рассылаем заново, как у бюджета: иначе у устройств,
            // где проигравшая категория осталась жива (перенаправление ещё не отработало), версии совпали бы при
            // разном состоянии, и никто не прислал бы более новую — устройства разошлись бы навсегда (I-26).
            dao.setMeta(SyncRowMetaEntity("category", change.pk, change.hlc, deleted = true))
            rebroadcast("category", change.pk)
        }
        // OR IGNORE: перенаправление от слияния (сводится LWW) важнее выведенного из совпадения имён.
        asLocalChange {
            sql.exec("INSERT OR IGNORE INTO category_redirect(from_id, into_id) VALUES (?, ?)", loser, winner)
        }
        redirects.putIfAbsent(loser, winner)
        return true
    }

    /**
     * Два разных бюджета с одним ключом `(категория, валюта, период)` (категория может быть `NULL` — «на всё»)
     * считаются одним: побеждает меньший id, как с категориями. На бюджеты никто не ссылается — перенаправления не нужны.
     * Ключ сравнивается по уже перенаправленной категории [row] (бюджет мог прийти на слитую категорию).
     * @return true — изменение обработано здесь.
     */
    private suspend fun resolveBudgetClash(change: RowChange, row: JsonObject): Boolean {
        val other = sql.query(
            "SELECT id FROM budget WHERE category_id IS ? AND currency_code = ? AND period = ? AND id <> ? ORDER BY id",
            row.str("category_id"), row.str("currency_code"), row.str("period"), change.pk,
        ) { it.getText(0) }.firstOrNull() ?: return false

        if (change.pk < other) {
            // Чужой бюджет побеждает: свой удаляем как обычную локальную правку (расходится по устройствам).
            asLocalChange { sql.exec("DELETE FROM budget WHERE id = ?", other) }
            writeRow("budget", change.pk, row)
            dao.setMeta(SyncRowMetaEntity("budget", change.pk, change.hlc, deleted = false))
        } else {
            // Свой побеждает: чужой не вставляем, ставим надгробие — его удаление у автора придёт следующим обменом.
            // Если это правка уже существующей у нас строки, ключ которой стал занят, — её тоже убираем (как локальную
            // правку: удаление расходится), иначе строка осталась бы здесь в старом виде, а у других — исчезла.
            if (readRow("budget", change.pk) != null) asLocalChange { sql.exec("DELETE FROM budget WHERE id = ?", change.pk) }
            dao.setMeta(SyncRowMetaEntity("budget", change.pk, change.hlc, deleted = true))
            // Надгробие рассылаем сами (новой версией): иначе, если победитель потом исчезнет раньше, чем дойдёт до
            // автора проигравшего, у автора она осталась бы жить, а у остальных — нет.
            rebroadcast("budget", change.pk)
        }
        return true
    }

    /**
     * Страховка к [resolveBudgetClash]: дубликаты ключа бюджета, возникшие не от прихода строки (например, перенос
     * бюджетов при слиянии категорий), — остаётся меньший id. Правило детерминировано, поэтому устройства сходятся.
     */
    private suspend fun dedupeBudgets() {
        val hasDuplicates = sql.exists(
            "SELECT 1 FROM budget b WHERE EXISTS (SELECT 1 FROM budget o WHERE o.id < b.id AND o.category_id IS b.category_id " +
                "AND o.currency_code = b.currency_code AND o.period = b.period) LIMIT 1",
        )
        if (!hasDuplicates) return
        asLocalChange {
            sql.exec(
                "DELETE FROM budget WHERE id IN (SELECT b.id FROM budget b WHERE EXISTS (SELECT 1 FROM budget o WHERE o.id < b.id " +
                    "AND o.category_id IS b.category_id AND o.currency_code = b.currency_code AND o.period = b.period))",
            )
        }
    }

    /**
     * Категории, у которых есть перенаправление и конечная категория цепочки уже здесь: переносим их операции/бюджеты и
     * удаляем, если опустели — то же, что делается в момент прихода перенаправления ([applyUpsert]), но и для случая,
     * когда конечная категория пришла позже. Правило детерминировано.
     */
    private suspend fun sweepRedirectedCategories(redirects: Map<String, String>) {
        for (from in redirects.keys.toList()) {
            if (readRow("category", from) == null) continue
            val target = resolve(from, redirects)
            if (target == from || readRow("category", target) == null) continue
            asLocalChange {
                repointCategory(from, target)
                deleteCategoryIfUnused(from)
            }
        }
    }

    private suspend fun repointCategory(from: String, into: String) {
        sql.exec("UPDATE txn SET category_id = ? WHERE category_id = ?", into, from)
        sql.exec("UPDATE budget SET category_id = ? WHERE category_id = ?", into, from)
        sql.exec("UPDATE recurrence SET category_id = ? WHERE category_id = ?", into, from)
        sql.exec("UPDATE category SET parent_id = ? WHERE parent_id = ?", into, from)
    }

    private suspend fun deleteCategoryIfUnused(id: String) {
        if (readRow("category", id) != null && !isReferenced("category", id)) sql.exec("DELETE FROM category WHERE id = ?", id)
    }

    private suspend fun rewriteRedirects(table: String, row: JsonObject, redirects: Map<String, String>): JsonObject {
        val column = when (table) {
            "txn", "budget", "recurrence" -> "category_id"
            "category" -> "parent_id"
            else -> return row
        }
        val original = row.str(column) ?: return row
        val id = resolveExisting(original, redirects)
        return if (id == original) row else JsonObject(row + (column to JsonPrimitive(id)))
    }

    /**
     * Цепочка перенаправлений от [id]: X → Y → Z. Встречные слияния (X в Y на одном устройстве, Y в X на другом) дают
     * цикл — тогда его концом считается категория с меньшим id, одинаково на всех устройствах.
     * @return узлы цепочки по порядку и узлы, которые считаются её концом (один — либо весь цикл).
     */
    private fun chain(id: String, redirects: Map<String, String>): Pair<List<String>, List<String>> {
        val nodes = mutableListOf(id)
        while (nodes.size <= 32) {
            val next = redirects[nodes.last()] ?: return nodes to listOf(nodes.last())
            val seen = nodes.indexOf(next)
            if (seen >= 0) return nodes to nodes.subList(seen, nodes.size).sorted()
            nodes += next
        }
        return nodes to listOf(nodes.last())
    }

    /** Конечная категория цепочки перенаправлений. */
    private fun resolve(id: String, redirects: Map<String, String>): String = chain(id, redirects).second.first()

    /**
     * Самая дальняя по цепочке категория, которая здесь существует (в цикле — с меньшим id); ни одной — конец цепочки
     * (тогда строка отложится до прихода категории).
     */
    private suspend fun resolveExisting(id: String, redirects: Map<String, String>): String {
        val (nodes, ends) = chain(id, redirects)
        ends.firstOrNull { readRow("category", it) != null }?.let { return it }
        return nodes.lastOrNull { readRow("category", it) != null } ?: ends.first()
    }

    private suspend fun hasMissingRefs(table: String, row: JsonObject): Boolean =
        REFS[table].orEmpty().any { (column, target) ->
            val value = row.str(column) ?: return@any false
            val (targetTable, targetColumn) = target
            !sql.exists("SELECT 1 FROM `$targetTable` WHERE `$targetColumn` = ? LIMIT 1", value)
        }

    private suspend fun isReferenced(table: String, pk: String): Boolean =
        REFERENCED_BY[table].orEmpty().any { (refTable, column) ->
            sql.exists("SELECT 1 FROM `$refTable` WHERE `$column` = ? LIMIT 1", pk)
        }

    private suspend fun changesCurrencyOfUsedAccount(id: String, row: JsonObject): Boolean {
        val local = sql.query("SELECT currency_code FROM account WHERE id = ?", id) { it.getText(0) }.firstOrNull() ?: return false
        if (local == row.str("currency_code")) return false
        // W17: как `AccountRepository.isInUse` (A1.6) — повторяющееся правило тоже фиксирует валюту счёта.
        return sql.exists("SELECT 1 FROM txn WHERE account_id = ? OR to_account_id = ? LIMIT 1", id, id) ||
            sql.exists("SELECT 1 FROM recurrence WHERE account_id = ? LIMIT 1", id)
    }

    /**
     * Производные правки (перенос операций по перенаправлению, удаление опустевшей категории, разрешение одноимённых
     * категорий) — обычные локальные изменения: триггеры их захватывают, при выгрузке они получают версию новее всего
     * увиденного и расходятся по устройствам. Иначе итог зависел бы от порядка, в котором устройство получило файлы (I-26).
     */
    private suspend fun <T> asLocalChange(block: suspend () -> T): T {
        dao.setState(SyncStateEntity(enabled = true, applying = false))
        try {
            return block()
        } finally {
            dao.setState(SyncStateEntity(enabled = true, applying = true))
        }
    }

    private suspend fun rebroadcast(table: String, pk: String) =
        sql.exec("INSERT OR REPLACE INTO sync_outbox(table_name, pk) VALUES (?, ?)", table, pk)

    // ---------------------------------------------------------------- строки целиком

    private fun pkWhere(table: String): String = SyncTriggers.TABLES.first { it.name == table }.pkExpr("`$table`")

    private suspend fun readRow(table: String, pk: String): JsonObject? =
        sql.query("SELECT * FROM `$table` WHERE ${pkWhere(table)} = ?", pk) { st ->
            JsonObject((0 until st.getColumnCount()).associate { i ->
                st.getColumnName(i) to when (st.getColumnType(i)) {
                    SqlRunner.TYPE_NULL -> JsonNull
                    SqlRunner.TYPE_INTEGER -> JsonPrimitive(st.getLong(i))
                    // в схеме REAL нет; на всякий случай — текстом, без потери точности
                    else -> JsonPrimitive(st.getText(i))
                }
            })
        }.firstOrNull()

    /** Строка целиком: UPDATE по ключу, а если такой строки нет — INSERT (UPSERT в SQLite Android 8 нет). */
    private suspend fun writeRow(table: String, pk: String, row: JsonObject) {
        val columns = row.keys.toList()
        val values: Array<Any?> = columns.map { column ->
            when (val value = row.getValue(column)) {
                is JsonNull -> null
                is JsonPrimitive -> if (value.isString) value.content else value.longOrNull ?: value.content
                else -> value.toString()
            }
        }.toTypedArray()
        sql.exec(
            "UPDATE `$table` SET ${columns.joinToString { "`$it` = ?" }} WHERE ${pkWhere(table)} = ?",
            *values, pk,
        )
        if (sql.changes() == 0L) {
            sql.exec(
                "INSERT INTO `$table` (${columns.joinToString { "`$it`" }}) VALUES (${columns.joinToString { "?" }})",
                *values,
            )
        }
    }

    // ---------------------------------------------------------------- служебное

    private suspend fun writeDeviceInfo(me: String) {
        val seen = folder.list(SyncPaths.CHANGES).filter { it != me && !it.startsWith(".") }
            .associateWith { settings.get(cursorKey(it))?.toLongOrNull() ?: 0L }
        val info = DeviceInfo(
            deviceId = me,
            name = settings.get(KEY_DEVICE_NAME).orEmpty(),
            schemaVersion = AppDatabase.DATA_VERSION,
            lastSeq = settings.get(KEY_SEQ)?.toLongOrNull() ?: 0L,
            seen = seen,
            primary = isPrimary(),
            updatedAt = now(),
        )
        folder.write(SyncPaths.device(me), syncJson.encodeToString(DeviceInfo.serializer(), info).toByteArray())
        set(KEY_CARD_AT, now().toString())
    }

    private suspend fun loadClock(me: String): Hlc =
        settings.get(KEY_HLC)?.let { runCatching { Hlc.decode(it) }.getOrNull() }?.copy(deviceId = me) ?: Hlc.zero(me)

    private suspend fun saveClock(clock: Hlc) = set(KEY_HLC, clock.encode())

    private suspend fun set(key: String, value: String) = settings.set(AppSettingEntity(key, value))

    companion object {
        // `sync.` — привязаны к устройству: триггеры их не захватывают, бэкап не переносит.
        const val KEY_DEVICE_ID = "sync.device_id"
        const val KEY_DEVICE_NAME = "sync.device_name"
        const val KEY_PRIMARY = "sync.primary"
        /** id через запятую, под которыми устройство писало в папку до возврата к копии БД. */
        internal const val KEY_RETIRED_IDS = "sync.retired_ids"
        /** Базу вернули к копии, и синхронизация из-за этого выключена — пояснение на экране. */
        const val KEY_RESTORED = "sync.restored"
        private const val KEY_REPLACING = "sync.replacing"
        private const val KEY_PAUSED = "sync.paused"
        /** Подключение не закончено: категории других устройств ещё не пришли ([finishJoin]). */
        private const val KEY_JOINING = "sync.joining"
        private const val KEY_HLC = "sync.hlc"
        private const val KEY_SEQ = "sync.seq"
        /** Номер, занятый начатой выгрузкой: пока ключ есть, файл мог не записаться ([closeJournalGaps]). */
        private const val KEY_SEQ_OPEN = "sync.seq_open"
        /** [SnapshotFile.seq] своего снимка — чтобы не читать его ради одного числа. */
        private const val KEY_SNAPSHOT_SEQ = "sync.snapshot_seq"
        private const val KEY_CARD_AT = "sync.card_at"
        private const val KEY_CLEANUP_AT = "sync.cleanup_at"
        private const val RECEIVED_PREFIX = "sync.received."
        private const val CURSOR_PREFIX = "sync.cursor."
        /** S5: не появлявшееся дольше устройство не блокирует очистку (90 суток). */
        private const val STALE_MS = 90L * 24 * 60 * 60 * 1000
        /** Автоочистка — не чаще раза в сутки и только когда своих пачек больше порога. */
        private const val CLEANUP_INTERVAL_MS = 24L * 60 * 60 * 1000
        private const val CLEANUP_FILE_THRESHOLD = 200
        /** Карточку без изменений перезаписываем раз в 12 часов — чтобы устройство не казалось пропавшим. */
        private const val HEARTBEAT_MS = 12L * 60 * 60 * 1000
        /** Насколько чужие часы могут опережать наши, чтобы мы под них подстраивались (сутки). */
        private const val MAX_CLOCK_LEAD_MS = 24L * 60 * 60 * 1000
        /** Сколько раз пробовать применить чужое при пустом outbox; последняя попытка применяет в любом случае. */
        private const val IMPORT_ATTEMPTS = 5
        private fun cursorKey(device: String) = "$CURSOR_PREFIX$device"

        /** Порядок применения вставок/правок (родители раньше детей); удаления — в обратном. */
        private val TABLE_ORDER = listOf(
            "currency", "account", "category", "category_redirect", "import_batch",
            "txn", "budget", "recurrence", "import_alias", "app_setting",
        )

        /** На строки этих таблиц никто не ссылается. */
        private val LEAF_TABLES = setOf("txn", "budget", "recurrence", "import_alias", "app_setting")

        /** Ссылки строки: столбец → (таблица, столбец). Нет цели — изменение откладывается. */
        private val REFS: Map<String, List<Pair<String, Pair<String, String>>>> = mapOf(
            "account" to listOf("currency_code" to ("currency" to "code")),
            "category" to listOf("parent_id" to ("category" to "id")),
            "txn" to listOf(
                "account_id" to ("account" to "id"),
                "to_account_id" to ("account" to "id"),
                "currency_code" to ("currency" to "code"),
                "to_currency_code" to ("currency" to "code"),
                "category_id" to ("category" to "id"),
                "import_batch_id" to ("import_batch" to "id"),
            ),
            "budget" to listOf("category_id" to ("category" to "id"), "currency_code" to ("currency" to "code")),
            "recurrence" to listOf(
                "account_id" to ("account" to "id"),
                "category_id" to ("category" to "id"),
                "currency_code" to ("currency" to "code"),
            ),
        )

        private const val HAS_META = "SELECT 1 FROM sync_row_meta m WHERE 1"

        private const val UNUSED_SEED_CATEGORY =
            "category.id GLOB 'seed-*' AND NOT EXISTS (SELECT 1 FROM txn t WHERE t.category_id = category.id) " +
                "AND NOT EXISTS (SELECT 1 FROM budget b WHERE b.category_id = category.id) " +
                "AND NOT EXISTS (SELECT 1 FROM recurrence r WHERE r.category_id = category.id) " +
                "AND NOT EXISTS (SELECT 1 FROM category c WHERE c.parent_id = category.id)"

        /** Кто ссылается на строку таблицы: (таблица, столбец). Используемую строку удаление не трогает. */
        private val REFERENCED_BY: Map<String, List<Pair<String, String>>> = mapOf(
            "currency" to listOf(
                "account" to "currency_code", "txn" to "currency_code", "txn" to "to_currency_code",
                "budget" to "currency_code", "recurrence" to "currency_code",
            ),
            "account" to listOf("txn" to "account_id", "txn" to "to_account_id", "recurrence" to "account_id"),
            "category" to listOf(
                "txn" to "category_id", "budget" to "category_id", "recurrence" to "category_id", "category" to "parent_id",
            ),
            "import_batch" to listOf("txn" to "import_batch_id", "category" to "import_batch_id"),
        )
    }
}

private fun JsonObject?.str(column: String): String? =
    (this?.get(column) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
