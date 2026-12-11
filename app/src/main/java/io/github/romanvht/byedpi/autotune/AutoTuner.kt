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
    private const val MAX_ROUNDS = 4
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

    private data class Scored(val command: String, val percent: Int, val elapsed: Long)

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
        val hosts = DomainListUtils.getActiveDomains(app).map { MatrixTester.hostOf(it) }
            .filter { it.contains('.') }.distinct().shuffled(Random(7)).take(12)

        val tried = mutableSetOf<String>()
        val pool = mutableListOf<Scored>()
        val allCells = mutableListOf<MatrixTester.Cell>()
        var candidates = StrategySources.candidates(app, currentCmd, full)
        var round = 0

        while (true) {
            round++
            val resolved = candidates.map { it.replace("{sni}", "\"$sni\"") }
            progress = "Раунд $round: тестирую ${resolved.size} стратегий…"
            stepDone = 0
            stepTotal = 0
            val ranked = stage1(app, sni, candidates)
            if (cancelled) return Outcome.CANCELLED
            if (ranked == null) {
                if (round == 1) {
                    status(app, "Тест не удался (нет результатов)")
                    return Outcome.FAILED
                }
                break
            }
            tried += resolved
            pool += ranked.map { Scored(it.command, it.successPercentage, it.elapsedMs) }

            val shortlist = (ranked.filter { it.successPercentage >= 20 }.take(SHORTLIST).map { it.command } +
                listOfNotNull(currentCmd.takeIf { round == 1 })).distinct()
                .ifEmpty { ranked.take(3).map { it.command } }

            if (dnsForMatrix.isNotEmpty()) {
                val cells = MatrixTester.run(
                    app, shortlist, dnsForMatrix, hosts, cfg.host, cfg.port,
                    isCancelled = { cancelled }, onProgress = { progress = "Раунд $round. $it" },
                    onStep = { d, t -> stepDone = d; stepTotal = t },
                )
                allCells += cells
            }
            if (cancelled) return Outcome.CANCELLED

            val bestNow = bestCell(allCells)
            val bestPercent = bestNow?.percent ?: ranked.first().successPercentage
            if (bestPercent >= TARGET || round >= MAX_ROUNDS) break

            progress = "Лучший результат $bestPercent% < $TARGET% — придумываю новые стратегии (раунд ${round + 1})…"
            val parents = pool.sortedWith(compareByDescending<Scored> { it.percent }.thenBy { it.elapsed })
                .take(5).map { it.command } + listOfNotNull(bestNow?.command)
            val fresh = StrategySources.evolve(parents, tried, 40)
            if (fresh.isEmpty()) break
            candidates = fresh
        }

        // ---- итог ----
        val best = bestCell(allCells)
        val poolBest = pool.maxWithOrNull(compareBy<Scored> { it.percent }.thenBy { -it.elapsed })

        val topCommands = (allCells.sortedWith(cellOrder()).map { it.command } +
            pool.sortedWith(compareByDescending<Scored> { it.percent }.thenBy { it.elapsed }).map { it.command })
            .distinct().take(8)
        if (topCommands.isNotEmpty()) StrategySources.saveTop(app, topCommands)

        val summary = allCells.sortedWith(cellOrder()).distinctBy { it.command to it.dns }.take(3)
            .joinToString("\n") { "• ${it.percent}% · ${it.dns} · ${it.command.take(60)}" }
        prefs.edit { putString(AutoKeys.MATRIX, summary) }

        if (best == null) {
            // DNS-матрицу получить не удалось — применяем лучшую стратегию по обычному тесту, DNS не трогаем
            if (poolBest == null || poolBest.percent < MIN_GOOD_PERCENT) {
                status(app, "Ничего подходящего (раундов: $round)")
                return Outcome.NO_GOOD
            }
            prefs.edit(commit = true) {
                putString("byedpi_cmd_args", poolBest.command)
                putBoolean("byedpi_enable_cmd_settings", true)
                putLong(AutoKeys.LAST_TUNE, System.currentTimeMillis())
            }
            status(app, "Выбрана стратегия ${poolBest.percent}% (DNS не проверялся), раундов: $round")
            return Outcome.SWITCHED
        }

        if (best.percent < MIN_GOOD_PERCENT) {
            status(app, "Ничего подходящего: лучшее ${best.percent}% (раундов: $round)")
            return Outcome.NO_GOOD
        }

        val cur = allCells.firstOrNull { it.command == currentCmd && it.dns == currentDns }
        if (cur != null && cur.percent >= best.percent && cur.avgMs <= best.avgMs * 115 / 100) {
            status(app, "Текущая пара остаётся лучшей: ${cur.percent}% (раундов: $round)")
            prefs.edit { putLong(AutoKeys.LAST_TUNE, System.currentTimeMillis()) }
            return Outcome.KEPT
        }

        prefs.edit(commit = true) {
            putString("byedpi_cmd_args", best.command)
            putBoolean("byedpi_enable_cmd_settings", true)
            putString("dns_ip", best.dns)
            putLong(AutoKeys.LAST_TUNE, System.currentTimeMillis())
        }
        val tail = if (best.percent < TARGET) " (цель $TARGET% не достигнута)" else ""
        status(app, "Выбрано: ${best.percent}%, DNS ${best.dns}, ${best.avgMs} мс, раундов: $round$tail")
        return Outcome.SWITCHED
    }

    private fun cellOrder(): Comparator<MatrixTester.Cell> =
        compareByDescending<MatrixTester.Cell> { it.percent }.thenBy { it.avgMs }

    private fun bestCell(cells: List<MatrixTester.Cell>): MatrixTester.Cell? = cells.sortedWith(cellOrder()).firstOrNull()

    fun status(context: Context, text: String) {
        val time = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date())
        context.getPreferences().edit { putString(AutoKeys.LAST_STATUS, "$time — $text") }
    }
}
