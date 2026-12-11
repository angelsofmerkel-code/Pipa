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

/**
 * Проверка пар «стратегия × DNS». Так же, как в реальной работе VPN: имя резолвится выбранным DNS,
 * а к ciadpi приложение подключается уже по IP (SOCKS5 CONNECT), TLS идёт с настоящим SNI.
 */
object MatrixTester {
    data class Cell(val command: String, val dns: String, val ok: Int, val total: Int, val avgMs: Long,
                    val okHosts: Set<String> = emptySet()) {
        val percent: Int get() = if (total == 0) 0 else ok * 100 / total
    }

    fun hostOf(site: String): String =
        site.removePrefix("https://").removePrefix("http://").substringBefore('/').substringBefore(':').trim()

    suspend fun run(
        app: Context,
        commands: List<String>,
        dnsList: List<String>,
        hosts: List<String>,
        proxyHost: String,
        proxyPort: Int,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
        onStep: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<Cell> {
        if (commands.isEmpty() || dnsList.isEmpty() || hosts.isEmpty()) return emptyList()

        // 1. Резолвим все сайты каждым DNS один раз.
        onProgress("Резолвлю ${hosts.size} сайтов через ${dnsList.size} DNS…")
        val resolved: Map<String, Map<String, String?>> = coroutineScope {
            dnsList.map { dns ->
                async(Dispatchers.IO) {
                    dns to hosts.map { h -> async(Dispatchers.IO) { h to DnsPicker.resolveA(dns, h) } }
                        .awaitAll().toMap()
                }
            }.awaitAll().toMap()
        }

        // 2. Для каждой стратегии поднимаем ciadpi и гоняем все DNS.
        val cells = mutableListOf<Cell>()
        onStep(0, commands.size)
        for ((index, command) in commands.withIndex()) {
            if (isCancelled()) break
            onStep(index, commands.size)
            onProgress("Пары стратегия × DNS: стратегия ${index + 1} из ${commands.size}")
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
                    val ips = resolved[dns] ?: continue
                    val results = coroutineScope {
                        hosts.map { h ->
                            async(Dispatchers.IO) { fetch(host, cfg.port, h, ips[h], 6000) }
                        }.awaitAll()
                    }
                    val okTimes = results.filter { it.first }.map { it.second }
                    val okSet = hosts.indices.filter { results[it].first }.map { hosts[it] }.toSet()
                    cells += Cell(
                        command, dns, okTimes.size, hosts.size,
                        if (okTimes.isEmpty()) Long.MAX_VALUE / 4 else okTimes.sum() / okTimes.size,
                        okSet,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // движок не запустился с этой командой — пропускаем стратегию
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

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw java.io.IOException("eof")
            off += n
        }
    }

    /** true + время (мс), если через прокси по IP получен HTTP-ответ по TLS с SNI = host. */
    private fun fetch(proxyHost: String, proxyPort: Int, host: String, ip: String?, timeoutMs: Int): Pair<Boolean, Long> {
        if (ip == null) return false to 0L
        val parts = ip.split(".")
        if (parts.size != 4) return false to 0L
        val t0 = System.nanoTime()
        val raw = Socket()
        try {
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress(proxyHost, proxyPort), 3000)
            val out = raw.getOutputStream()
            val inp = raw.getInputStream()
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val hello = ByteArray(2)
            readFully(inp, hello)
            if (hello[0] != 5.toByte() || hello[1] != 0.toByte()) return false to 0L
            val req = byteArrayOf(
                5, 1, 0, 1,
                parts[0].toInt().toByte(), parts[1].toInt().toByte(), parts[2].toInt().toByte(), parts[3].toInt().toByte(),
                (443 shr 8).toByte(), (443 and 0xFF).toByte(),
            )
            out.write(req)
            out.flush()
            val head = ByteArray(4)
            readFully(inp, head)
            if (head[1] != 0.toByte()) return false to 0L
            val skip = when (head[3].toInt()) {
                1 -> 6
                4 -> 18
                3 -> inp.read() + 2
                else -> return false to 0L
            }
            readFully(inp, ByteArray(skip))

            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            val so = ssl.outputStream
            so.write(
                ("GET / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n")
                    .toByteArray()
            )
            so.flush()
            val si = ssl.inputStream
            val buf = ByteArray(8192)
            val first = si.read(buf)
            if (first < 5 || String(buf, 0, 5) != "HTTP/") return false to 0L
            var total = first
            val deadline = t0 + timeoutMs * 1_000_000L
            try {
                while (total < 262_144 && System.nanoTime() < deadline) {
                    val n = si.read(buf)
                    if (n < 0) break
                    total += n
                }
            } catch (_: Exception) {
                // ответ уже получен; обрыв при дочитывании не считаем провалом
            }
            return true to (System.nanoTime() - t0) / 1_000_000
        } catch (_: Exception) {
            return false to 0L
        } finally {
            try { raw.close() } catch (_: Exception) { }
        }
    }
}
