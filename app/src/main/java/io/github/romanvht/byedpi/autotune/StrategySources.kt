package io.github.romanvht.byedpi.autotune

import android.content.Context
import androidx.core.content.edit
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.utility.getPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Источники стратегий: встроенный список + список мейнтейнера ByeByeDPI + свой список из вашего репозитория.
 * Каждая строка проверяется: ciadpi — это только SOCKS-прокси, но мы всё равно не даём удалённому списку
 * менять адрес/порт прослушивания и прочие служебные флаги.
 */
object StrategySources {
    private const val CACHE_FILE = "remote_strategies.txt"
    private const val TOP_FILE = "auto_top.txt"
    private const val UPSTREAM_PATH = "app/src/main/assets/proxytest_strategies.list"
    private const val UPSTREAM_REPO = "romanvht/ByeByeDPI"
    private const val UPSTREAM_BRANCH = "main"
    private const val OWN_PATH = "strategies/custom.list"
    private const val SOURCES_PATH = "strategies/sources.txt"

    private val TOKEN = Regex("^[-A-Za-z0-9:+,._=\"{}]+$")
    private val DENIED_SHORT = setOf('i', 'p', 'I', 'w', 'D', 'E', 'x')
    private val DENIED_LONG = setOf("--ip", "--port", "--conn-ip", "--pidfile", "--daemon", "--transparent", "--debug")

    fun isValid(line: String): Boolean {
        if (line.length > 300) return false
        val tokens = line.trim().split(Regex("\\s+"))
        if (tokens.isEmpty() || tokens.size > 60) return false
        if (!tokens[0].startsWith("-")) return false
        for (t in tokens) {
            if (!TOKEN.matches(t)) return false
            if (t.startsWith("--")) {
                if (t.substringBefore('=') in DENIED_LONG) return false
            } else if (t.length >= 2 && t[0] == '-' && t[1] in DENIED_SHORT) {
                return false
            }
        }
        return true
    }

    fun parse(text: String): List<String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && isValid(it) }
            .distinct()
            .toList()

    private fun mirrors(repo: String, branch: String, path: String) = listOf(
        "https://raw.githubusercontent.com/$repo/$branch/$path",
        "https://cdn.jsdelivr.net/gh/$repo@$branch/$path",
    )

    private fun download(url: String): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", "AutoDpiTv")
        try {
            if (c.responseCode != 200) null
            else c.inputStream.bufferedReader().use { it.readText() }.takeIf { it.length < 300_000 }
        } finally {
            c.disconnect()
        }
    } catch (_: Exception) {
        null
    }

    /** true — список изменился, false — без изменений, null — сеть/источники недоступны. */
    suspend fun refresh(context: Context): Boolean? = withContext(Dispatchers.IO) {
        val sources = mutableListOf(mirrors(UPSTREAM_REPO, UPSTREAM_BRANCH, UPSTREAM_PATH))
        if (BuildConfig.STRATEGIES_REPO.isNotBlank()) {
            sources += mirrors(BuildConfig.STRATEGIES_REPO, BuildConfig.STRATEGIES_BRANCH, OWN_PATH)
        }
        val all = linkedSetOf<String>()
        var any = false
        for (urls in sources) {
            for (u in urls) {
                val text = download(u) ?: continue
                all += parse(text)
                any = true
                break
            }
        }
        // Дополнительные источники: ссылки из strategies/sources.txt в вашем репозитории (до 10 штук, только https)
        if (BuildConfig.STRATEGIES_REPO.isNotBlank()) {
            val list = mirrors(BuildConfig.STRATEGIES_REPO, BuildConfig.STRATEGIES_BRANCH, SOURCES_PATH)
                .firstNotNullOfOrNull { download(it) }
            list?.lineSequence()?.map { it.trim() }
                ?.filter { it.startsWith("https://") }?.distinct()?.take(10)
                ?.forEach { u ->
                    download(u)?.let { all += parse(it); any = true }
                }
        }
        if (!any) return@withContext null
        val file = File(context.filesDir, CACHE_FILE)
        val old = if (file.exists()) file.readText() else ""
        val new = all.joinToString("\n")
        file.writeText(new)
        context.getPreferences().edit {
            putLong(AutoKeys.LAST_FETCH, System.currentTimeMillis())
            putInt(AutoKeys.REMOTE_COUNT, all.size)
        }
        old != new
    }

    private fun builtin(context: Context): List<String> =
        parse(context.assets.open("proxytest_strategies.list").bufferedReader().use { it.readText() })

    private fun remote(context: Context): List<String> {
        val f = File(context.filesDir, CACHE_FILE)
        return if (f.exists()) parse(f.readText()) else emptyList()
    }

    fun readTop(context: Context): List<String> {
        val f = File(context.filesDir, TOP_FILE)
        return if (f.exists()) f.readLines().map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
    }

    fun saveTop(context: Context, commands: List<String>) {
        File(context.filesDir, TOP_FILE).writeText(commands.joinToString("\n"))
    }

    /** full — всё; иначе текущая + прошлые лучшие + новые из удалённых списков. */
    fun candidates(context: Context, current: String, full: Boolean): List<String> {
        val builtin = builtin(context)
        val remote = remote(context)
        val everything = (remote + builtin).distinct()
        val top = readTop(context)
        val list = if (full || top.isEmpty()) everything
        else (top + remote.filter { it !in builtin }).distinct()
        return (listOf(current).filter { it.isNotBlank() } + list + mutants(top)).distinct()
    }

    private val NUM = Regex("^(-[dsofrt])(-?\\d+)([+a-z,]*)$")

    /** «Самообучение»: варианты лучших стратегий с чуть изменёнными числовыми параметрами (позиции, TTL). */
    fun mutants(best: List<String>, limit: Int = 24): List<String> {
        val out = mutableListOf<String>()
        for (cmd in best.take(3)) {
            val tokens = cmd.trim().split(Regex("\\s+"))
            val variants = mutableListOf<String>()
            tokens.forEachIndexed { i, t ->
                val m = NUM.matchEntire(t) ?: return@forEachIndexed
                val n = m.groupValues[2].toIntOrNull() ?: return@forEachIndexed
                if (n == 0) return@forEachIndexed
                for (d in intArrayOf(-2, -1, 1, 2)) {
                    val nn = n + d
                    if (nn == 0 || (nn > 0) != (n > 0) || Math.abs(nn) > 500) continue
                    val copy = tokens.toMutableList()
                    copy[i] = m.groupValues[1] + nn + m.groupValues[3]
                    variants += copy.joinToString(" ")
                }
            }
            variants.shuffle()
            out += variants.take(limit / 3)
        }
        return out.filter { isValid(it) }.distinct()
    }

    private fun groups(cmd: String): List<List<String>> {
        val out = mutableListOf<MutableList<String>>()
        for (t in cmd.trim().split(Regex("\\s+"))) {
            if (t.startsWith("-") && t.length > 1 && !t[1].isDigit() || out.isEmpty()) out += mutableListOf(t)
            else out.last() += t
        }
        return out
    }

    private fun flagOf(group: List<String>): String =
        if (group[0].startsWith("--")) group[0].substringBefore('=') else group[0].take(2)

    /**
     * «Додумывание» новых стратегий из лучших найденных: числовые мутации, замена типа обхода (split↔disorder)
     * и скрещивание параметров двух родителей. Возвращает только ещё не проверенные и допустимые команды.
     */
    fun evolve(parents: List<String>, tried: Set<String>, limit: Int = 40): List<String> {
        val rnd = java.util.Random()
        val base = parents.distinct().take(6)
        val numeric = mutableListOf<String>()
        val swaps = mutableListOf<String>()
        val crosses = mutableListOf<String>()

        for (cmd in base) {
            val tokens = cmd.trim().split(Regex("\\s+"))
            tokens.forEachIndexed { i, t ->
                val m = NUM.matchEntire(t)
                if (m != null) {
                    val n = m.groupValues[2].toIntOrNull()
                    if (n != null && n != 0) {
                        for (d in intArrayOf(-4, -2, -1, 1, 2, 4)) {
                            val nn = n + d
                            if (nn == 0 || (nn > 0) != (n > 0) || Math.abs(nn) > 500) continue
                            val copy = tokens.toMutableList()
                            copy[i] = m.groupValues[1] + nn + m.groupValues[3]
                            numeric += copy.joinToString(" ")
                        }
                    }
                }
                val sw = Regex("^-([sd])(.*)$").matchEntire(t)
                if (sw != null) {
                    val copy = tokens.toMutableList()
                    copy[i] = "-" + (if (sw.groupValues[1] == "s") "d" else "s") + sw.groupValues[2]
                    swaps += copy.joinToString(" ")
                }
            }
        }
        for (a in base) for (b in base) {
            if (a == b) continue
            val ga = groups(a)
            val gb = groups(b)
            for (g in gb) {
                val f = flagOf(g)
                val idx = ga.indexOfFirst { flagOf(it) == f }
                val merged = ga.toMutableList()
                if (idx >= 0) merged[idx] = g else merged += listOf(g)
                crosses += merged.joinToString(" ") { it.joinToString(" ") }
            }
        }
        val pools = listOf(numeric, swaps, crosses).map { l -> l.filter { isValid(it) && it !in tried }.distinct().shuffled(rnd) }
        val out = linkedSetOf<String>()
        var k = 0
        while (out.size < limit && pools.any { k < it.size }) {
            for (p in pools) if (k < p.size && out.size < limit) out += p[k]
            k++
        }
        return out.toList()
    }
}
