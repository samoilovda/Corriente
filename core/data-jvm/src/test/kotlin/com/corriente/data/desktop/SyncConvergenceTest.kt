package com.corriente.data.desktop

import com.corriente.data.db.entity.CategoryKind
import com.corriente.data.db.entity.TxnKind
import com.corriente.data.model.Txn
import com.corriente.data.recurrence.RecurrenceRule
import com.corriente.data.sync.SyncIntegrityException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.random.Random

/**
 * I-26 на JVM: три устройства, случайные правки и обмен в случайном порядке, в том числе перемещения и переименования
 * категорий, повторяющиеся платежи, пауза обмена и очистка. `SYNC_SEEDS`/`SYNC_STEPS` — более долгий прогон.
 */
class SyncConvergenceTest : SyncHarness() {

    @Test
    fun `случайные правки сходятся`() = runBlocking {
        val steps = System.getenv("SYNC_STEPS")?.toIntOrNull() ?: 150
        for (seed in 1..(System.getenv("SYNC_SEEDS")?.toIntOrNull() ?: 10)) run(seed, steps)
    }

    private suspend fun run(seed: Int, steps: Int) {
        val rnd = Random(seed)
        createFolder()
        val devices = arrayOf(Device("a"), Device("b"), Device("c"))
        val (a, b, c) = devices
        a.account(); a.account("Карта")
        listOf("Дом", "Еда вне дома", "Дорога").forEachIndexed { i, n -> a.category("cat-$i", n) }
        a.start(); b.join(); c.join()
        val paused = mutableSetOf<Device>()
        repeat(steps) { step ->
            now += rnd.nextLong(1, 60_000)
            val d = devices[rnd.nextInt(3)]
            val categories = d.categories.observeActive().first().filter { it.kind == CategoryKind.EXPENSE && !it.id.startsWith("seed-") || it.id == "seed-exp-groceries" }
            val category = categories.randomOrNull(rnd)
            val txns = d.txns.observeAll().first().filterIsInstance<Txn.Expense>()
            val rules = d.recurrences.getAll()
            runCatching {
                when (rnd.nextInt(18)) {
                    0, 1 -> d.expense(d.anyAccount(), rnd.nextLong(1, 10_000), category?.id)
                    2 -> txns.randomOrNull(rnd)?.let { d.setAmount(it, rnd.nextLong(1, 10_000)) }
                    3 -> txns.randomOrNull(rnd)?.let { d.txns.deleteById(it.id) }
                    4 -> d.categories.create(NAMES.random(rnd), CategoryKind.EXPENSE, if (rnd.nextBoolean()) category?.id else null, step)
                    5, 6 -> category?.let { d.move(it.id, if (rnd.nextInt(4) == 0) null else categories.random(rnd).id) }
                    7 -> category?.let { d.rename(it.id, NAMES.random(rnd)) }
                    8 -> category?.let { d.categories.mergeInto(it.id, categories.random(rnd).id) }
                    9 -> category?.let { d.categories.deleteIfUnused(it.id) }
                    10 -> category?.let { old ->
                        d.categories.deleteIfUnused(old.id)
                        d.categories.create(old.name, CategoryKind.EXPENSE, null, step)
                    }
                    11 -> d.budgets.create(category?.id, money(rnd.nextLong(1, 1_000)), today)
                    12 -> d.recurrences.create(TxnKind.EXPENSE, d.anyAccount(), category?.id, money(100), null, RecurrenceRule.EveryNDays(3), today)
                    13 -> rules.randomOrNull(rnd)?.let { d.recurrences.recordRun(it.id, it.nextRunOn.plusDays(3), null) }
                    14 -> rules.randomOrNull(rnd)?.let { d.recurrences.delete(it.id) }
                    15 -> if (paused.add(d)) d.engine.disable() else {
                        paused -= d
                        if (d === a) d.start() else d.join()
                    }
                    16 -> if (d !in paused && rnd.nextInt(4) == 0) d.engine.cleanup()
                    else -> if (d !in paused) d.engine.sync()
                }
                d.stampEdits()
            }.exceptionOrNull()?.let { if (it is SyncIntegrityException) throw AssertionError("seed $seed step $step", it) }
        }
        paused.forEach { if (it === a) it.start() else it.join() }
        assertConverged(*devices, label = "seed $seed")
    }

    private companion object {
        val NAMES = listOf("Такси", "Кофе", "Аптека", "Кино", "Книги")
    }
}
