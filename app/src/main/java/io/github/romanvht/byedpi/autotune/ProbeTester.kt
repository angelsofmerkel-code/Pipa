package io.github.romanvht.byedpi.autotune

import android.content.Context
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.NativeEngine
import io.github.romanvht.byedpi.utility.testConfiguration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Симптомы, на которые можно пожаловаться кнопкой. */
enum class Problem(val title: String) {
    FOREVER("Грузится вечно"),
    STUTTER("Идёт рывками"),
    HIGHQ("Тормозит в высоком качестве"),
}

/**
 * Целевые замеры под каждый симптом (через ciadpi, DNS-резолв нужным сервером, подключение по IP, TLS с настоящим SNI):
 *  FOREVER — доля успешных соединений с серверами видео и время отклика;
 *  STUTTER — повторные попытки (нестабильность) + загрузка картинки с замером «подвисаний» >1,2 с;
 *  HIGHQ   — пропускная способность на параллельных загрузках + устойчивость при нагрузке.
 * Скачать сам ролик нельзя (ссылки подписаны), поэтому скорость мерится на картинках i.ytimg.com.
 */
object ProbeTester {
    data class Result(val okPct: Int, val medianMs: Long, val p90Ms: Long, val stalls: Int, val mbps: Double)
    data class Cell(val command: String, val dns: String, val r: Result)

    const val IMG_HOST = "i.ytimg.com"
    private const val IMG_PATH = "/vi/dQw4w9WgXcQ/maxresdefault.jpg"

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw java.io.IOException("eof")
            off += n
        }
    }

    /** SOCKS5 CONNECT по IP + TLS с SNI=host. null — не получилось. Закрывать должен вызывающий. */
    private fun connect(proxyHost: String, proxyPort: Int, host: String, ip: String?, timeoutMs: Int): SSLSocket? {
        if (ip == null) return null
        val parts = ip.split(".")
        if (parts.size != 4) return null
        val raw = Socket()
        try {
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress(proxyHost, proxyPort), 3000)
            val out = raw.getOutputStream()
            val inp = raw.getInputStream()
            out.write(byteArrayOf(5, 1, 0)); out.flush()
            val hello = ByteArray(2); readFully(inp, hello)
            if (hello[0] != 5.toByte() || hello[1] != 0.toByte()) { raw.close(); return null }
            out.write(
                byteArrayOf(
                    5, 1, 0, 1,
                    parts[0].toInt().toByte(), parts[1].toInt().toByte(), parts[2].toInt().toByte(), parts[3].toInt().toByte(),
                    (443 shr 8).toByte(), (443 and 0xFF).toByte(),
                )
            )
            out.flush()
            val head = ByteArray(4); readFully(inp, head)
            if (head[1] != 0.toByte()) { raw.close(); return null }
            val skip = when (head[3].toInt()) {
                1 -> 6
                4 -> 18
                3 -> inp.read() + 2
                else -> { raw.close(); return null }
            }
            readFully(inp, ByteArray(skip))
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            return ssl
        } catch (_: Exception) {
            try { raw.close() } catch (_: Exception) { }
            return null
        }
    }

    /** Время до первого байта ответа (мс) или null. */
    private fun ttfb(proxyHost: String, proxyPort: Int, host: String, ip: String?, timeoutMs: Int): Long? {
        val t0 = System.nanoTime()
        val s = connect(proxyHost, proxyPort, host, ip, timeoutMs) ?: return null
        return try {
            s.outputStream.write("GET / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
            s.outputStream.flush()
            val b = ByteArray(16)
            val n = s.inputStream.read(b)
            if (n >= 5 && String(b, 0, 5) == "HTTP/") (System.nanoTime() - t0) / 1_000_000 else null
        } catch (_: Exception) {
            null
        } finally {
            try { s.close() } catch (_: Exception) { }
        }
    }

    private class Dl(val ok: Boolean, val bytes: Long, val ms: Long, val stalls: Int)

    /** Скачивает картинку целиком; stalls — паузы между чтениями дольше 1,2 с. */
    private fun download(proxyHost: String, proxyPort: Int, ip: String?, timeoutMs: Int): Dl {
        val t0 = System.nanoTime()
        val s = connect(proxyHost, proxyPort, IMG_HOST, ip, 6000) ?: return Dl(false, 0, 0, 0)
        try {
            s.soTimeout = timeoutMs
            s.outputStream.write("GET $IMG_PATH HTTP/1.1\r\nHost: $IMG_HOST\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
            s.outputStream.flush()
            val buf = ByteArray(16384)
            val deadline = t0 + timeoutMs * 1_000_000L
            var total = 0L
            var stalls = 0
            var statusOk: Boolean? = null
            var last = System.nanoTime()
            while (System.nanoTime() < deadline) {
                val n = s.inputStream.read(buf)
                val now = System.nanoTime()
                if (n < 0) {
                    return Dl(statusOk == true && total > 20_000, total, (now - t0) / 1_000_000, stalls)
                }
                if (statusOk == null) statusOk = n >= 12 && String(buf, 0, 12).contains(" 200")
                if (statusOk != true) return Dl(false, total, (now - t0) / 1_000_000, stalls)
                if ((now - last) / 1_000_000 > 1200 && total > 0) stalls++
                last = now
                total += n
            }
            return Dl(false, total, timeoutMs.toLong(), stalls)
        } catch (_: Exception) {
            return Dl(false, 0, (System.nanoTime() - t0) / 1_000_000, 0)
        } finally {
            try { s.close() } catch (_: Exception) { }
        }
    }

    private fun pct(sorted: List<Long>, p: Int): Long =
        if (sorted.isEmpty()) 0L else sorted[minOf(sorted.size - 1, sorted.size * p / 100)]

    private suspend fun probe(
        problem: Problem, ph: String, pp: Int, video: Map<String, String?>, imgIp: String?,
    ): Result = coroutineScope {
        val entries = video.entries.toList()
        suspend fun ttfbRound(count: Int, offset: Int): List<Long?> = coroutineScope {
            (0 until count).map { i ->
                val e = entries[(i + offset) % entries.size]
                async(Dispatchers.IO) { ttfb(ph, pp, e.key, e.value, 5000) }
            }.awaitAll()
        }
        when (problem) {
            Problem.FOREVER -> {
                val res = ttfbRound(entries.size, 0) + ttfbRound(entries.size, 0)
                val ok = res.filterNotNull().sorted()
                Result(ok.size * 100 / res.size, pct(ok, 50), pct(ok, 90), 0, 0.0)
            }
            Problem.STUTTER -> {
                val times = mutableListOf<Long?>()
                for (r in 0 until 3) times += ttfbRound(minOf(8, entries.size), r)
                val dls = (0 until 3).map { download(ph, pp, imgIp, 15000) }
                val ok = times.filterNotNull().sorted()
                val total = times.size + dls.size
                val okAll = ok.size + dls.count { it.ok }
                Result(okAll * 100 / total, pct(ok, 50), pct(ok, 90), dls.sumOf { it.stalls } + dls.count { !it.ok }, 0.0)
            }
            Problem.HIGHQ -> {
                val load = ttfbRound(16, 0)
                var bytes = 0L
                var wallMs = 0L
                var dlOk = 0
                var dlTotal = 0
                for (round in 0 until 2) {
                    val t0 = System.nanoTime()
                    val dls = (0 until 6).map { async(Dispatchers.IO) { download(ph, pp, imgIp, 20000) } }.awaitAll()
                    wallMs += (System.nanoTime() - t0) / 1_000_000
                    bytes += dls.filter { it.ok }.sumOf { it.bytes }
                    dlOk += dls.count { it.ok }
                    dlTotal += dls.size
                }
                val ok = load.filterNotNull().sorted()
                val mbps = if (wallMs > 0) bytes * 8.0 / (wallMs / 1000.0) / 1_000_000.0 else 0.0
                Result((ok.size + dlOk) * 100 / (load.size + dlTotal), pct(ok, 50), pct(ok, 90), 0, mbps)
            }
        }
    }

    suspend fun run(
        app: Context,
        problem: Problem,
        commands: List<String>,
        dnsList: List<String>,
        videoHosts: List<String>,
        proxyHost: String,
        proxyPort: Int,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
        onStep: (Int, Int) -> Unit,
    ): List<Cell> {
        if (commands.isEmpty() || dnsList.isEmpty() || videoHosts.isEmpty()) return emptyList()
        onProgress("Резолвлю адреса через ${dnsList.size} DNS…")
        val resolved: Map<String, Pair<Map<String, String?>, String?>> = coroutineScope {
            dnsList.map { dns ->
                async(Dispatchers.IO) {
                    val v = videoHosts.map { h -> async(Dispatchers.IO) { h to DnsPicker.resolveA(dns, h) } }.awaitAll().toMap()
                    val img = DnsPicker.resolveA(dns, IMG_HOST)
                    dns to (v to img)
                }
            }.awaitAll().toMap()
        }
        val cells = mutableListOf<Cell>()
        onStep(0, commands.size)
        for ((index, command) in commands.withIndex()) {
            if (isCancelled()) break
            onProgress("Проверяю стратегию ${index + 1} из ${commands.size}")
            onStep(index, commands.size)
            val cfg = runCatching { testConfiguration(app, command, proxyHost, proxyPort) }.getOrNull() ?: continue
            val host = when (cfg.host) {
                "0.0.0.0" -> "127.0.0.1"
                "::", "[::]" -> "::1"
                else -> cfg.host
            }
            val engine = NativeEngine(app, Mode.Proxy, foreground = false)
            try {
                engine.start(cfg)
                delay(700)
                for (dns in dnsList) {
                    if (isCancelled()) break
                    val (video, img) = resolved[dns] ?: continue
                    val usable = video.filterValues { it != null }
                    cells += Cell(command, dns, probe(problem, host, cfg.port, if (usable.isEmpty()) video else usable, img))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                withContext(NonCancellable) {
                    try { engine.stop() } catch (_: Exception) { }
                    delay(400)
                }
            }
        }
        onStep(commands.size, commands.size)
        return cells
    }
}
