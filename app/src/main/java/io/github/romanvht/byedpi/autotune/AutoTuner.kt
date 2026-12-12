package io.github.romanvht.byedpi.autotune

import android.content.Context
import androidx.core.content.edit
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.StrategyResult
import io.github.romanvht.byedpi.services.appStatus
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
    @Volatile internal var cancelled = false
    @Volatile var progress: String = ""
        internal set

    @Volatile var stepDone: Int = 0
        internal set
    @Volatile var stepTotal: Int = 0
        internal set

    val isBusy: Boolean get() = running.get()

    fun cancel() {
        if (!running.get()) return
        cancelled = true
        progress = "Останавливаю подбор…"
        TestService.stop()
    }

    suspend fun run(context: Context, full: Boolean): Outcome = guarded(context) { tune(it, full) }

    suspend fun runProblem(context: Context, problem: Problem): Outcome =
        guarded(context) { ProblemTuner.tune(it, problem) }

    private suspend fun guarded(context: Context, block: suspend (Context) -> Outcome): Outcome {
        if (!running.compareAndSet(false, true)) return Outcome.BUSY
        cancelled = false
        val app = context.applicationContext
        val prefs = app.getPreferences()
        val mode = prefs.mode()
        val wasRunning = NativeEngine.running(app) != null || appStatus.first == AppStatus.Running
        var outcome = Outcome.FAILED
        try {
            outcome = block(app)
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

    private val YT_WORDS = listOf("youtube", "youtu.be", "googlevideo", "ytimg", "ggpht", "googleapis", "googleusercontent")

    /** Только YouTube: ~8 сайтов самого сервиса/API/картинок + ~6 серверов видео googlevideo. */
    private fun pickHosts(app: Context): List<String> {
        fun fromAsset(name: String) = try {
            app.assets.open(name).bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
        val active = DomainListUtils.getActiveDomains(app).map { MatrixTester.hostOf(it) }
        val all = (active + fromAsset("proxytest_youtube.sites").map { MatrixTester.hostOf(it) } +
            fromAsset("proxytest_googlevideo.sites").map { MatrixTester.hostOf(it) })
            .filter { h -> h.contains('.') && YT_WORDS.any { h.contains(it) } }.distinct()
        val video = all.filter { it.contains("googlevideo") && it.contains("---") }.shuffled(Random(7)).take(6)
        val service = all.filter { it !in video && !it.contains("---") }.take(14 - video.size)
        return service + video
    }

    /** На время подбора проверяем только списки YouTube и googlevideo — остальное не нужно. */
    private fun focusOnYoutube(app: Context) {
        DomainListUtils.syncLists(app)
        val lists = DomainListUtils.getAllLists(app)
        DomainListUtils.saveLists(app, lists.map { it.copy(isActive = it.id == "youtube" || it.id == "googlevideo") })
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

        withContext(Dispatchers.IO) { focusOnYoutube(app) }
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
            rememberBest(app, stage1Best.command, currentDns)
            val ok = applyPair(app, stage1Best.command, currentDns)
            status(app, (if (ok) "Применена" else "НЕ УДАЛОСЬ применить") +
                " стратегия ${stage1Best.successPercentage}% (DNS не проверялся), $rounds")
            return Outcome.SWITCHED
        }

        val bestEffFinal = eff(best, r)
        if (bestEffFinal < MIN_GOOD_PERCENT) {
            status(app, "Ничего подходящего: лучшее $bestEffFinal% ($rounds)")
            return Outcome.NO_GOOD
        }

        rememberBest(app, best.command, best.dns)
        val unreachable = hosts.size - reach(allCells + finalCells)
        val ceilingNote = if (unreachable > 0) ", недоступных сайтов: $unreachable" else ""
        val cur = measured.firstOrNull { it.command == currentCmd && it.dns == currentDns }
        val was = cur?.let { "было ${eff(it, r)}%" } ?: "текущая пара не проверялась"

        if (best.command == currentCmd && best.dns == currentDns) {
            status(app, "Текущая пара и есть лучшая: $bestEffFinal% ($rounds$ceilingNote)")
            return Outcome.KEPT
        }

        val ok = applyPair(app, best.command, best.dns)
        val tail = if (bestEffFinal < TARGET) ", цель $TARGET% не достигнута" else ""
        status(
            app,
            (if (ok) "ПРИМЕНЕНО" else "НЕ УДАЛОСЬ ПРИМЕНИТЬ") +
                ": $bestEffFinal% (${best.ok}/${best.total}), $was; DNS ${best.dns}, ${best.avgMs} мс; $rounds$ceilingNote$tail"
        )
        return Outcome.SWITCHED
    }

    /** Запоминает лучшую найденную пару — её можно применить кнопкой, даже если автоприменение не сработало. */
    fun rememberBest(app: Context, command: String, dns: String) {
        app.getPreferences().edit(commit = true) {
            putString(AutoKeys.BEST_CMD, command)
            putString(AutoKeys.BEST_DNS, dns)
        }
    }

    /** Записывает стратегию и DNS в настройки и проверяет, что они действительно сохранились (3 попытки). */
    fun applyPair(app: Context, command: String, dns: String): Boolean {
        val prefs = app.getPreferences()
        repeat(3) {
            prefs.edit(commit = true) {
                putString("byedpi_cmd_args", command)
                putBoolean("byedpi_enable_cmd_settings", true)
                putString("dns_ip", dns)
                putLong(AutoKeys.LAST_TUNE, System.currentTimeMillis())
            }
            if (prefs.getCmdArgs() == command && prefs.getStringNotNull("dns_ip", "") == dns) return true
            Thread.sleep(300)
        }
        return false
    }

    fun status(context: Context, text: String) {
        val time = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())
        context.getPreferences().edit { putString(AutoKeys.LAST_STATUS, "$time — $text") }
    }
}
