package io.github.romanvht.byedpi.autotune

import android.content.Context
import androidx.core.content.edit
import io.github.romanvht.byedpi.data.StrategyResult
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.utility.DomainListUtils
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getStringNotNull
import io.github.romanvht.byedpi.utility.mode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Подбор: этап 1 — быстрый тест стратегий (TestService), этап 2 — матрица «лучшие стратегии × лучшие DNS».
 * Если лучший результат ниже [TARGET]% — программа придумывает новые стратегии из лучших и повторяет (до [MAX_ROUNDS] раундов).
 */
object AutoTuner {
    enum class Outcome { SWITCHED, KEPT, NO_GOOD, FAILED, CANCELLED, BUSY }

    const val TARGET = 86
    private const val MAX_ROUNDS = 8
    private const val EVO_PER_ROUND = 36
    private const val EVO_BUDGET_MIN = 20L
    private const val MIN_GOOD_PERCENT = 40
    private const val SHORTLIST = 8
    private const val DNS_IN_MATRIX = 8

    private val running = AtomicBoolean(false)
    @Volatile private var cancelled = false
    @Volatile var progress: String = ""
        private set

    @Volatile var stepDone: Int = 0
        private set
    @Volatile var stepTotal: Int = 0
        private set

    val isBusy: Boolean get() = running.get()

    fun cancel() {
        if (!running.get()) return
        cancelled = true
        progress = "Останавливаю подбор…"
        TestService.stop()
    }

    suspend fun run(context: Context, full: Boolean): Outcome {
        if (!running.compareAndSet(false, true)) return Outcome.BUSY
        cancelled = false
        val app = context.applicationContext
        val prefs = app.getPreferences()
        val mode = prefs.mode()
        val wasRunning = NativeEngine.running(app) != null
        var outcome = Outcome.FAILED
        try {
            outcome = tune(app, full)
        } catch (e: Exception) {
            status(app, "Ошибка подбора: ${e.message}")
        } finally {
            progress = ""
            stepDone = 0
            stepTotal = 0
            if (wasRunning) {
                try {
                    ServiceManager.restart(app, mode)
                } catch (_: Exception) {
                }
            }
            running.set(false)
        }
        return outcome
    }

    private suspend fun stage1(app: Context, sni: String, raw: List<String>): List<StrategyResult>? {
        val prefs = app.getPreferences()
        prefs.edit(commit = true) {
            putBoolean("byedpi_proxytest_usercommands", true)
            putString("byedpi_proxytest_commands", raw.joinToString("\n"))
        }
        withContext(Dispatchers.Main) { TestService.start(app) }
        val finished = withTimeoutOrNull(40 * 60_000L) { TestService.awaitStopped(); true }
        if (finished == null) {
            TestService.stop()
            TestService.awaitStopped()
        }
        val wanted = raw.map { it.replace("{sni}", "\"$sni\"") }.toSet()
        return TestService.state.value.strategies
            .filter { it.isCompleted && it.totalRequests > 0 && it.command in wanted }
            .sortedWith(compareByDescending<StrategyResult> { it.successPercentage }.thenBy { it.elapsedMs })
            .takeIf { it.isNotEmpty() }
    }

    // ---- оценка с учётом «потолка»: сайты, не открывшиеся НИ в одной паре, не считаются провалом стратегии ----
    private fun reach(cells: List<MatrixTester.Cell>): Int = cells.flatMap { it.okHosts }.toSet().size
    private fun denom(reach: Int, total: Int) = maxOf(reach, (total * 6 + 9) / 10, 1)
    private fun eff(c: MatrixTester.Cell, reach: Int) = minOf(100, c.ok * 100 / denom(reach, c.total))
    private fun order(reach: Int): Comparator<MatrixTester.Cell> =
        compareByDescending<MatrixTester.Cell> { eff(it, reach) }.thenBy { it.avgMs }
    private fun bestOf(cells: List<MatrixTester.Cell>): MatrixTester.Cell? =
        cells.sortedWith(order(reach(cells))).firstOrNull()

    private fun pickHosts(app: Context): List<String> {
        val all = DomainListUtils.getActiveDomains(app).map { MatrixTester.hostOf(it) }
            .filter { it.contains('.') }.distinct().shuffled(Random(7))
        val yt = listOf("youtube", "googlevideo", "ytimg", "ggpht", "youtu.be", "gstatic", "googleapis")
        val ytHosts = all.filter { h -> yt.any { h.contains(it) } }.take(9)
        return (ytHosts + all.filter { it !in ytHosts }.take(12 - ytHosts.size)).take(12)
    }

    private suspend fun tune(app: Context, full: Boolean): Outcome {
        val prefs = app.getPreferences()
        val currentCmd = prefs.getCmdArgs()
        val currentDns = prefs.getStringNotNull("dns_ip", "1.1.1.1")
        val sni = prefs.getStringNotNull("byedpi_proxytest_sni", "google.com")

        progress = "Загружаю списки стратегий…"
        StrategySources.refresh(app)

        progress = "Проверяю DNS-серверы…"
        val dnsRank = DnsPicker.rank(currentDns)
        val dnsForMatrix = dnsRank.take(DNS_IN_MATRIX).map { it.server }.toMutableList()
        if (dnsRank.any { it.server == currentDns } && currentDns !in dnsForMatrix) dnsForMatrix += currentDns
        if (cancelled) return Outcome.CANCELLED

        withContext(Dispatchers.IO) { DomainListUtils.syncLists(app) }
        val cfg = NativeEngine.configuration(app)
        val hosts = pickHosts(app)

        val tried = mutableSetOf<String>()
        val pool = mutableListOf<StrategyGenome.Scored>()
        val allCells = mutableListOf<MatrixTester.Cell>()

        // ===== Раунд 1: массовый тест стратегий + матрица с DNS =====
        var round = 1
        val candidates = StrategySources.candidates(app, currentCmd, full)
        progress = "Раунд 1: тестирую ${candidates.size} стратегий…"
        stepDone = 0; stepTotal = 0
        val ranked = stage1(app, sni, candidates)
        if (cancelled) return Outcome.CANCELLED
        if (ranked == null) {
            status(app, "Тест не удался (нет результатов)")
            return Outcome.FAILED
        }
        tried += candidates.map { it.replace("{sni}", "\"$sni\"") }
        pool += ranked.map { StrategyGenome.Scored(it.command, it.successPercentage) }
        val stage1Best = ranked.first()

        val shortlist = (ranked.filter { it.successPercentage >= 20 }.take(SHORTLIST).map { it.command } + currentCmd)
            .distinct().ifEmpty { ranked.take(3).map { it.command } }

        if (dnsForMatrix.isNotEmpty()) {
            allCells += MatrixTester.run(
                app, shortlist, dnsForMatrix, hosts, cfg.host, cfg.port,
                isCancelled = { cancelled }, onProgress = { progress = "Раунд 1. $it" },
                onStep = { d, t -> stepDone = d; stepTotal = t },
            )
            pool += allCells.groupBy { it.command }.map { (c, l) -> StrategyGenome.Scored(c, l.maxOf { it.percent }) }
        }
        if (cancelled) return Outcome.CANCELLED

        // ===== Раунды 2+: генетический поиск новых стратегий (быстрый отсев на одном лучшем DNS) =====
        if (dnsForMatrix.isNotEmpty() && allCells.isNotEmpty()) {
            var bestEff = bestOf(allCells)?.let { eff(it, reach(allCells)) } ?: 0
            val evoDns = allCells.groupBy { it.dns }
                .maxByOrNull { (_, l) -> l.sumOf { it.ok } }?.key ?: dnsForMatrix.first()
            var stale = 0
            val started = System.nanoTime()
            while (bestEff < TARGET && round < MAX_ROUNDS && stale < 2 && !cancelled &&
                System.nanoTime() - started < EVO_BUDGET_MIN * 60_000_000_000L
            ) {
                round++
                progress = "Лучший результат $bestEff% < $TARGET% — придумываю новые стратегии (раунд $round)…"
                val fresh = StrategyGenome.generate(pool, tried, EVO_PER_ROUND)
                if (fresh.isEmpty()) break
                tried += fresh
                stepDone = 0; stepTotal = 0
                val cells = MatrixTester.run(
                    app, fresh, listOf(evoDns), hosts, cfg.host, cfg.port,
                    isCancelled = { cancelled }, onProgress = { progress = "Раунд $round (поиск). $it" },
                    onStep = { d, t -> stepDone = d; stepTotal = t },
                )
                allCells += cells
                pool += cells.map { StrategyGenome.Scored(it.command, it.percent) }
                val nb = bestOf(allCells)?.let { eff(it, reach(allCells)) } ?: 0
                if (nb > bestEff) { bestEff = nb; stale = 0 } else stale++
            }
        }
        if (cancelled) return Outcome.CANCELLED

        // ===== Финал: перепроверка лучших по ВСЕМ DNS (убирает «везение» одного замера) =====
        var finalCells: List<MatrixTester.Cell> = emptyList()
        if (dnsForMatrix.isNotEmpty() && allCells.isNotEmpty()) {
            val rAll = reach(allCells)
            val finalists = (allCells.sortedWith(order(rAll)).map { it.command }.distinct().take(6) +
                listOfNotNull(currentCmd.takeIf { c -> allCells.any { it.command == c } })).distinct()
            progress = "Финальная перепроверка ${finalists.size} лучших стратегий по ${dnsForMatrix.size} DNS…"
            stepDone = 0; stepTotal = 0
            finalCells = MatrixTester.run(
                app, finalists, dnsForMatrix, hosts, cfg.host, cfg.port,
                isCancelled = { cancelled }, onProgress = { progress = "Финал. $it" },
                onStep = { d, t -> stepDone = d; stepTotal = t },
            )
        }
        if (cancelled) return Outcome.CANCELLED

        // ---- итог ----
        val measured = if (finalCells.isNotEmpty()) finalCells else allCells
        val r = reach(allCells + finalCells)
        val sortedCells = measured.sortedWith(order(r))
        val best = sortedCells.firstOrNull()

        val topCommands = (sortedCells.map { it.command } +
            pool.sortedByDescending { it.percent }.map { it.command }).distinct().take(8)
        if (topCommands.isNotEmpty()) StrategySources.saveTop(app, topCommands)

        val summary = sortedCells.distinctBy { it.command to it.dns }.take(3)
            .joinToString("\n") { "• ${eff(it, r)}% (${it.ok}/${it.total}) · ${it.dns} · ${it.command.take(55)}" }
        prefs.edit { putString(AutoKeys.MATRIX, summary) }

        val rounds = "раундов: $round, проверено стратегий: ${tried.size}"
        if (best == null) {
            if (stage1Best.successPercentage < MIN_GOOD_PERCENT) {
                status(app, "Ничего подходящего ($rounds)")
                return Outcome.NO_GOOD
            }
            prefs.edit(commit = true) {
                putString("byedpi_cmd_args", stage1Best.command)
                putBoolean("byedpi_enable_cmd_settings", true)
                putLong(AutoKeys.LAST_TUNE, System.currentTimeMillis())
            }
            status(app, "Выбрана стратегия ${stage1Best.successPercentage}% (DNS не проверялся), $rounds")
            return Outcome.SWITCHED
        }

        val bestEffFinal = eff(best, r)
        if (bestEffFinal < MIN_GOOD_PERCENT) {
            status(app, "Ничего подходящего: лучшее $bestEffFinal% ($rounds)")
            return Outcome.NO_GOOD
        }

        val unreachable = hosts.size - reach(allCells + finalCells)
        val ceilingNote = if (unreachable > 0) ", недоступных сайтов: $unreachable" else ""

        val cur = measured.firstOrNull { it.command == currentCmd && it.dns == currentDns }
        if (cur != null && eff(cur, r) >= bestEffFinal && cur.avgMs <= best.avgMs * 115 / 100) {
            status(app, "Текущая пара остаётся лучшей: ${eff(cur, r)}% ($rounds$ceilingNote)")
            prefs.edit { putLong(AutoKeys.LAST_TUNE, System.currentTimeMillis()) }
            return Outcome.KEPT
        }

        prefs.edit(commit = true) {
            putString("byedpi_cmd_args", best.command)
            putBoolean("byedpi_enable_cmd_settings", true)
            putString("dns_ip", best.dns)
            putLong(AutoKeys.LAST_TUNE, System.currentTimeMillis())
        }
        val tail = if (bestEffFinal < TARGET) ", цель $TARGET% не достигнута" else ""
        status(app, "Выбрано: $bestEffFinal% (${best.ok}/${best.total}), DNS ${best.dns}, ${best.avgMs} мс; $rounds$ceilingNote$tail")
        return Outcome.SWITCHED
    }

    fun status(context: Context, text: String) {
        val time = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())
        context.getPreferences().edit { putString(AutoKeys.LAST_STATUS, "$time — $text") }
    }
}
