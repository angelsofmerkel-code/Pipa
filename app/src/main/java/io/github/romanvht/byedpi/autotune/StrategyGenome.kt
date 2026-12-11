package io.github.romanvht.byedpi.autotune

import java.util.Random

/**
 * Генетический генератор стратегий. В отличие от простого «подкручивания чисел» у лучших,
 * он учится по ВСЕЙ проверенной популяции: считает, какие «гены» (параметры вида -s1+s, -d3, -t6, -An…)
 * встречаются в удачных стратегиях, и собирает из них новые комбинации, а также меняет TTL, позиции,
 * тип разбиения и поддельный SNI.
 */
object StrategyGenome {
    data class Scored(val command: String, val percent: Int)

    private val NUM = Regex("^(-[A-Za-z])(-?\\d+)([+a-z,]*)$")
    private val SNI_ALT = listOf(
        "google.com", "www.google.com", "gstatic.com", "ya.ru", "vk.com", "mail.ru", "gosuslugi.ru", "sberbank.ru",
    )

    private fun <T> weighted(items: List<T>, rnd: Random, w: (T) -> Double): T {
        val total = items.sumOf(w)
        var r = rnd.nextDouble() * total
        for (i in items) {
            r -= w(i)
            if (r <= 0) return i
        }
        return items.last()
    }

    private fun flagOfStr(group: String) = StrategySources.flagOf(group.split(" "))

    private fun micro(tokens: MutableList<String>, rnd: Random) {
        val numeric = tokens.indices.filter { NUM.matches(tokens[it]) }
        when (rnd.nextInt(4)) {
            0, 1 -> if (numeric.isNotEmpty()) {
                val i = numeric[rnd.nextInt(numeric.size)]
                val m = NUM.matchEntire(tokens[i])!!
                val n = m.groupValues[2].toIntOrNull() ?: return
                val nn = if (m.groupValues[1] == "-t") 2 + rnd.nextInt(11)
                else n + intArrayOf(-3, -2, -1, 1, 2, 3)[rnd.nextInt(6)]
                if (nn != 0 && (n == 0 || (nn > 0) == (n > 0)) && Math.abs(nn) <= 500) {
                    tokens[i] = m.groupValues[1] + nn + m.groupValues[3]
                }
            }
            2 -> {
                val idx = tokens.indices.filter { Regex("^-[sd].*$").matches(tokens[it]) }
                if (idx.isNotEmpty()) {
                    val i = idx[rnd.nextInt(idx.size)]
                    tokens[i] = "-" + (if (tokens[i][1] == 's') "d" else "s") + tokens[i].substring(2)
                }
            }
            else -> {
                val i = tokens.indexOf("-n")
                if (i >= 0 && i + 1 < tokens.size) tokens[i + 1] = "\"" + SNI_ALT[rnd.nextInt(SNI_ALT.size)] + "\""
            }
        }
    }

    fun generate(pool: List<Scored>, tried: Set<String>, limit: Int): List<String> {
        if (pool.isEmpty()) return emptyList()
        val rnd = Random()
        val sorted = pool.sortedByDescending { it.percent }.distinctBy { it.command }
        val elite = sorted.take(maxOf(5, sorted.size * 4 / 10))

        class Stat(var sum: Int = 0, var n: Int = 0)
        val stats = HashMap<String, Stat>()
        for (s in sorted) for (g in StrategySources.groups(s.command)) {
            val st = stats.getOrPut(g.joinToString(" ")) { Stat() }
            st.sum += s.percent
            st.n++
        }
        val byFlag: Map<String, List<String>> = stats.keys.groupBy { flagOfStr(it) }
        fun geneWeight(key: String): Double {
            val st = stats[key]!!
            val m = st.sum.toDouble() / st.n + 5
            return m * m
        }
        fun pickGene(flag: String): String = weighted(byFlag.getValue(flag), rnd) { geneWeight(it) }

        // частота и средняя позиция флагов у элиты — для «свежих» скелетов
        val freq = HashMap<String, Int>()
        val posSum = HashMap<String, Int>()
        for (e in elite) StrategySources.groups(e.command).forEachIndexed { idx, g ->
            val f = StrategySources.flagOf(g)
            freq[f] = (freq[f] ?: 0) + 1
            posSum[f] = (posSum[f] ?: 0) + idx
        }

        fun build(): String? {
            val mode = rnd.nextInt(10)
            val parent = weighted(elite, rnd) { (it.percent + 5.0) * (it.percent + 5.0) }
            val pg = StrategySources.groups(parent.command).map { it.joinToString(" ") }.toMutableList()
            when {
                mode < 5 -> { // скрещивание с общим пулом генов
                    for (i in pg.indices) if (rnd.nextDouble() < 0.45) pg[i] = pickGene(flagOfStr(pg[i]))
                    if (rnd.nextDouble() < 0.25 && pg.size < 6) {
                        val used = pg.map { flagOfStr(it) }.toSet()
                        val free = byFlag.keys.filter { it !in used }
                        if (free.isNotEmpty()) pg += pickGene(free[rnd.nextInt(free.size)])
                    }
                    if (rnd.nextDouble() < 0.15 && pg.size > 2) pg.removeAt(rnd.nextInt(pg.size))
                }
                mode < 8 -> Unit // только мутации ниже
                else -> { // свежий скелет из самых частых флагов элиты
                    val flags = freq.keys.toMutableList()
                    val chosen = mutableListOf<String>()
                    repeat(2 + rnd.nextInt(3)) {
                        if (flags.isEmpty()) return@repeat
                        val f = weighted(flags, rnd) { (freq[it] ?: 1).toDouble() }
                        flags.remove(f)
                        chosen += f
                    }
                    chosen.sortBy { (posSum[it] ?: 0).toDouble() / (freq[it] ?: 1) }
                    pg.clear()
                    chosen.forEach { f -> byFlag[f]?.let { pg += pickGene(f) } }
                }
            }
            if (pg.isEmpty()) return null
            val tokens = pg.flatMap { it.split(" ") }.toMutableList()
            repeat(1 + rnd.nextInt(2)) { if (mode >= 5 || rnd.nextDouble() < 0.3) micro(tokens, rnd) }
            return tokens.joinToString(" ")
        }

        val out = linkedSetOf<String>()
        var tries = 0
        while (out.size < limit && tries < limit * 60) {
            tries++
            val c = build() ?: continue
            if (c !in tried && StrategySources.isValid(c)) out += c
        }
        return out.toList()
    }
}
