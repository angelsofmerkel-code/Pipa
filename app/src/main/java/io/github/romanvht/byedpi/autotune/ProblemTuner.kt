package io.github.romanvht.byedpi.autotune

import android.content.Context
import androidx.core.content.edit
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getStringNotNull
import java.util.Locale
import java.util.Random

private typealias Cell = ProbeTester.Cell
private typealias Res = ProbeTester.Result

/**
 * Точечная донастройка под симптом. Не перебирает всё заново: берёт текущую стратегию, лучшие из прошлых подборов
 * и несколько новых вариантов, мерит именно «больное» место и меняет настройки, только если стало заметно лучше.
 */
object ProblemTuner {
    private fun order(p: Problem): Comparator<Cell> = when (p) {
        Problem.FOREVER -> compareByDescending<Cell> { it.r.okPct / 5 }.thenBy { it.r.medianMs }
        Problem.STUTTER -> compareByDescending<Cell> { it.r.okPct / 5 }.thenBy { it.r.stalls }.thenBy { it.r.p90Ms }
        Problem.HIGHQ -> compareByDescending<Cell> { if (it.r.okPct >= 90) 1 else 0 }
            .thenByDescending { it.r.mbps }.thenByDescending { it.r.okPct }
    }

    private fun describe(p: Problem, r: Res): String = when (p) {
        Problem.FOREVER -> "успех ${r.okPct}%, отклик ${r.medianMs} мс"
        Problem.STUTTER -> "стабильность ${r.okPct}%, подвисаний ${r.stalls}, отклик p90 ${r.p90Ms} мс"
        Problem.HIGHQ -> "≈${String.format(Locale.US, "%.1f", r.mbps)} Мбит/с, успех ${r.okPct}%"
    }

    private fun improved(p: Problem, n: Res, b: Res): Boolean = when (p) {
        Problem.FOREVER -> n.okPct >= b.okPct + 5 || (n.okPct >= b.okPct - 2 && n.medianMs * 100 <= b.medianMs * 75)
        Problem.STUTTER -> n.okPct >= b.okPct + 3 ||
            (n.okPct >= b.okPct - 2 && (n.stalls < b.stalls || n.p90Ms * 100 <= b.p90Ms * 75))
        Problem.HIGHQ -> (n.okPct >= 90 && b.okPct < 90) ||
            (n.okPct >= b.okPct - 5 && n.mbps > 0.3 && n.mbps >= b.mbps * 1.2)
    }

    /** Убирает «запасные» группы после -A (авто-переключение), из-за которых бывают рывки. */
    private fun stripAuto(cmd: String): String? {
        val tokens = cmd.trim().split(Regex("\\s+"))
        val idx = tokens.indexOfFirst { it.startsWith("-A") }
        return if (idx > 0) tokens.take(idx).joinToString(" ") else null
    }

    private fun videoHosts(app: Context): List<String> {
        val fromList = try {
            app.assets.open("proxytest_googlevideo.sites").bufferedReader().readLines()
                .map { MatrixTester.hostOf(it) }.filter { it.contains("googlevideo") && it.contains("---") }
        } catch (_: Exception) {
            emptyList()
        }
        return (listOf("manifest.googlevideo.com", "redirector.googlevideo.com") +
            fromList.shuffled(Random(7)).take(10)).distinct()
    }

    suspend fun tune(app: Context, problem: Problem): AutoTuner.Outcome {
        val prefs = app.getPreferences()
        val currentCmd = prefs.getCmdArgs()
        val currentDns = prefs.getStringNotNull("dns_ip", "1.1.1.1")
        val title = "«${problem.title}»"

        AutoTuner.progress = "$title: проверяю DNS-серверы…"
        val dnsRank = DnsPicker.rank(currentDns)
        if (dnsRank.isEmpty()) {
            AutoTuner.status(app, "$title: ни один DNS не ответил, подбор невозможен")
            return AutoTuner.Outcome.FAILED
        }
        val baseDns = if (dnsRank.any { it.server == currentDns }) currentDns else dnsRank.first().server
        val dnsPhase2 = (dnsRank.take(6).map { it.server } + baseDns).distinct()
        if (AutoTuner.cancelled) return AutoTuner.Outcome.CANCELLED

        AutoTuner.progress = "$title: останавливаю обход на время проверки…"
        ServiceManager.waitStop()

        val cfg = NativeEngine.configuration(app)
        val hosts = videoHosts(app)
        val top = StrategySources.readTop(app)
        val pool = (listOf(currentCmd) + top).distinct()
        val fresh = StrategyGenome.generate(
            pool.mapIndexed { i, c -> StrategyGenome.Scored(c, maxOf(10, 100 - i * 6)) }, pool.toSet(), 10,
        )
        val stripped = if (problem == Problem.STUTTER) {
            pool.mapNotNull { stripAuto(it) }.filter { it !in pool && StrategySources.isValid(it) }
        } else emptyList()
        val candidates = (pool + stripped + fresh).distinct().take(24)

        // Фаза 1: все варианты на одном DNS
        val c1 = ProbeTester.run(
            app, problem, candidates, listOf(baseDns), hosts, cfg.host, cfg.port,
            isCancelled = { AutoTuner.cancelled },
            onProgress = { AutoTuner.progress = "$title. $it" },
            onStep = { d, t -> AutoTuner.stepDone = d; AutoTuner.stepTotal = t },
        )
        if (AutoTuner.cancelled) return AutoTuner.Outcome.CANCELLED
        if (c1.isEmpty()) {
            AutoTuner.status(app, "$title: проверка не удалась (нет результатов)")
            return AutoTuner.Outcome.FAILED
        }

        // Фаза 2: лучшие + текущая по нескольким DNS (адреса серверов у разных DNS разные)
        val ord = order(problem)
        val finalists = (c1.sortedWith(ord).take(4).map { it.command } +
            listOfNotNull(currentCmd.takeIf { c -> c1.any { it.command == c } })).distinct()
        AutoTuner.stepDone = 0
        AutoTuner.stepTotal = 0
        val c2 = ProbeTester.run(
            app, problem, finalists, dnsPhase2, hosts, cfg.host, cfg.port,
            isCancelled = { AutoTuner.cancelled },
            onProgress = { AutoTuner.progress = "$title, финал. $it" },
            onStep = { d, t -> AutoTuner.stepDone = d; AutoTuner.stepTotal = t },
        )
        if (AutoTuner.cancelled) return AutoTuner.Outcome.CANCELLED

        val measured = c2.ifEmpty { c1 }
        val sorted = measured.sortedWith(ord)
        val best = sorted.first()
        val base = measured.firstOrNull { it.command == currentCmd && it.dns == currentDns }
            ?: c1.firstOrNull { it.command == currentCmd && it.dns == baseDns }

        StrategySources.saveTop(app, (listOf(best.command) + top).distinct().take(8))
        prefs.edit {
            putString(
                AutoKeys.MATRIX,
                sorted.take(3).joinToString("\n") { "• ${it.dns} · ${describe(problem, it.r)} · ${it.command.take(45)}" },
            )
        }

        if (base != null && !improved(problem, best.r, base.r)) {
            AutoTuner.status(
                app,
                "$title: текущий вариант уже лучший (${describe(problem, base.r)}). " +
                    "Скорее всего, причина не в стратегии (провайдер, Wi-Fi, сам ТВ).",
            )
            return AutoTuner.Outcome.KEPT
        }
        if (best.r.okPct < 40) {
            AutoTuner.status(app, "$title: ничего подходящего (лучшее: ${describe(problem, best.r)})")
            return AutoTuner.Outcome.NO_GOOD
        }

        prefs.edit(commit = true) {
            putString("byedpi_cmd_args", best.command)
            putBoolean("byedpi_enable_cmd_settings", true)
            putString("dns_ip", best.dns)
            putLong(AutoKeys.LAST_TUNE, System.currentTimeMillis())
        }
        val before = base?.let { describe(problem, it.r) } ?: "нет замера"
        AutoTuner.status(app, "$title: было [$before] → стало [${describe(problem, best.r)}], DNS ${best.dns}")
        return AutoTuner.Outcome.SWITCHED
    }
}
