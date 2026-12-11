package io.github.romanvht.byedpi.autotune

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Random

/**
 * Проверяет DNS-серверы: отвечает ли и возвращает ли для YouTube адреса из диапазонов Google
 * (провайдерская подмена DNS обычно отдаёт заглушку).
 */
object DnsPicker {
    data class Result(val server: String, val ms: Long)
    data class Pick(val newDns: String?, val ranking: List<Result>)

    /** Яндекс DNS исключён (по просьбе владельца): любой адрес 77.88.* не используется. */
    fun isExcluded(ip: String) = ip.startsWith("77.88.")

    val CANDIDATES = listOf(
        // Cloudflare
        "1.1.1.1", "1.0.0.1",
        // Google
        "8.8.8.8", "8.8.4.4",
        // Quad9 (с фильтром и без)
        "9.9.9.9", "149.112.112.112", "9.9.9.10", "149.112.112.10",
        // AdGuard (с блокировкой рекламы и без)
        "94.140.14.14", "94.140.15.15", "94.140.14.140", "94.140.14.141",
        // OpenDNS
        "208.67.222.222", "208.67.220.220",
        // DNS.SB
        "185.222.222.222", "45.11.45.11",
        // Mullvad
        "194.242.2.2",
        // Control D
        "76.76.2.0", "76.76.10.0",
        // CleanBrowsing
        "185.228.168.9", "185.228.169.9",
        // DNS0.eu
        "193.110.81.0", "185.253.5.0",
        // Lumen (Level3)
        "4.2.2.1", "4.2.2.2", "4.2.2.3", "4.2.2.4",
        // Verisign / Neustar / Dyn
        "64.6.64.6", "64.6.65.6", "156.154.70.1", "156.154.71.1", "216.146.35.35", "216.146.36.36",
        // Comodo, SafeDNS, Hurricane Electric
        "8.26.56.26", "8.20.247.20", "195.46.39.39", "195.46.39.40", "74.82.42.42",
        // DNS.WATCH, UncensoredDNS, LibreDNS, Alternate DNS, Quad101, NextDNS
        "84.200.69.80", "84.200.70.40", "91.239.100.100", "89.233.43.71", "116.202.176.26",
        "76.76.19.19", "76.223.122.150", "101.101.101.101", "45.90.28.0", "45.90.30.0",
        // Comss.one (российский; часть сервисов подменяет на свои прокси)
        "83.220.169.155", "212.109.195.93",
    )
    private val NAMES = listOf("www.youtube.com", "i.ytimg.com")
    private val GOOGLE = listOf(
        "142.250.", "142.251.", "172.217.", "216.58.", "74.125.", "64.233.", "173.194.",
        "209.85.", "108.177.", "172.253.", "192.178.", "216.239.", "66.249.", "142.247.",
    )

    fun query(server: String, name: String): Pair<List<String>, Long>? {
        return try {
            val id = Random().nextInt(0xFFFF)
            val out = java.io.ByteArrayOutputStream()
            out.write(id shr 8); out.write(id and 0xFF)
            out.write(0x01); out.write(0x00)
            out.write(0); out.write(1); out.write(0); out.write(0); out.write(0); out.write(0); out.write(0); out.write(0)
            for (label in name.split('.')) {
                out.write(label.length)
                out.write(label.toByteArray(Charsets.US_ASCII))
            }
            out.write(0)
            out.write(0); out.write(1); out.write(0); out.write(1)
            val data = out.toByteArray()
            val t0 = System.nanoTime()
            DatagramSocket().use { s ->
                s.soTimeout = 1500
                s.send(DatagramPacket(data, data.size, InetAddress.getByName(server), 53))
                val buf = ByteArray(1500)
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                val ms = (System.nanoTime() - t0) / 1_000_000
                if (((buf[0].toInt() and 0xFF) shl 8 or (buf[1].toInt() and 0xFF)) != id) return null
                parse(buf, p.length) to ms
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun skipName(b: ByteArray, start: Int): Int {
        var i = start
        while (i < b.size) {
            val len = b[i].toInt() and 0xFF
            if (len == 0) return i + 1
            if (len and 0xC0 == 0xC0) return i + 2
            i += len + 1
        }
        return i
    }

    private fun parse(b: ByteArray, length: Int): List<String> {
        val ips = mutableListOf<String>()
        val qd = ((b[4].toInt() and 0xFF) shl 8) or (b[5].toInt() and 0xFF)
        val an = ((b[6].toInt() and 0xFF) shl 8) or (b[7].toInt() and 0xFF)
        var i = 12
        repeat(qd) { i = skipName(b, i) + 4 }
        repeat(an) {
            if (i >= length) return ips
            i = skipName(b, i)
            if (i + 10 > length) return ips
            val type = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            val rdlen = ((b[i + 8].toInt() and 0xFF) shl 8) or (b[i + 9].toInt() and 0xFF)
            i += 10
            if (type == 1 && rdlen == 4 && i + 4 <= length) {
                ips += (0 until 4).joinToString(".") { (b[i + it].toInt() and 0xFF).toString() }
            }
            i += rdlen
        }
        return ips
    }

    private fun score(server: String): Long? {
        var total = 0L
        for (name in NAMES) {
            val (ips, ms) = query(server, name) ?: return null
            if (ips.none { ip -> GOOGLE.any { ip.startsWith(it) } }) return null
            total += ms
        }
        return total
    }

    /** Первый публичный IPv4-адрес для имени через указанный DNS (две попытки), либо null. */
    fun resolveA(server: String, name: String): String? {
        val ips = (query(server, name) ?: query(server, name))?.first ?: return null
        return ips.firstOrNull { ip ->
            !(ip.startsWith("0.") || ip.startsWith("127.") || ip.startsWith("10.") || ip.startsWith("192.168.") ||
                ip.startsWith("169.254."))
        }
    }

    private fun scoreRetry(server: String): Long? = score(server) ?: score(server)

    /** Проверяет все серверы параллельно; возвращает рабочие, быстрейшие первыми (мс — среднее на запрос). */
    suspend fun rank(current: String): List<Result> = coroutineScope {
        (CANDIDATES + current).filter { it.isNotBlank() && !isExcluded(it) }.distinct()
            .map { s -> async(Dispatchers.IO) { scoreRetry(s)?.let { Result(s, it / NAMES.size) } } }
            .awaitAll().filterNotNull().sortedBy { it.ms }
    }

    /** newDns != null — DNS нужно сменить. Текущий остаётся, если он рабочий и не сильно медленнее лучшего. */
    suspend fun pick(current: String): Pick {
        val ranking = rank(current)
        if (ranking.isEmpty()) return Pick(null, ranking)
        val best = ranking.first()
        val cur = ranking.firstOrNull { it.server == current }
        val keep = cur != null && cur.ms <= best.ms * 13 / 10 + 10
        return Pick(if (keep || best.server == current) null else best.server, ranking)
    }
}
