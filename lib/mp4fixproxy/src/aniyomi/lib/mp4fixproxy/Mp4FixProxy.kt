package aniyomi.lib.mp4fixproxy

import android.util.Log
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.request.Method
import org.nanohttpd.protocols.http.response.Response
import org.nanohttpd.protocols.http.response.Response.newFixedLengthResponse
import org.nanohttpd.protocols.http.response.Status
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "Mp4FixProxy"
private val PORTS = 8766..8770
private const val MAX_MOOV = 32L * 1024 * 1024
private const val MIN_GAP = 20L * 1024 * 1024
private const val BLOCK = 2 * 1024 * 1024
private const val CACHED_BLOCKS = 16
private const val PREFETCH = 2

/** Parte de un archivo remoto y tamano total del archivo. */
class RangeData(val bytes: ByteArray, val total: Long)

/** Lee los bytes [from]..[to] (ambos incluidos). Cada servicio decide como obtenerlos. */
fun interface RangeReader {
    fun read(from: Long, to: Long): RangeData
}

/**
 * Sirve un MP4 mal intercalado como si estuviera bien ordenado.
 * Pide bloques grandes y arma la respuesta segun el plan de [Mp4Interleaver].
 * Diagnostico en http://127.0.0.1:8766/stats (o el siguiente puerto libre hasta 8770).
 */
object Mp4FixProxy {

    // Cada extension tiene su propia copia de la libreria y todas comparten proceso
    private var server: Server? = null

    private class Server(port: Int) : NanoHTTPD("127.0.0.1", port) {
        val boundPort = port
        override fun handle(session: IHTTPSession): Response = respond(session)
    }

    private val pool = Executors.newFixedThreadPool(4) { task -> Thread(task, TAG).apply { isDaemon = true } }
    private val downloaded = AtomicInteger()
    private val sources = LinkedHashMap<String, Source>()

    @Volatile
    private var lastEvent = "sin actividad"

    private class Source(val reader: RangeReader, val originalSize: Long, val plan: Plan) {
        private val blocks = object : LinkedHashMap<Long, Future<ByteArray>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Future<ByteArray>>) = size > CACHED_BLOCKS
        }

        private fun load(index: Long): Future<ByteArray> = blocks.getOrPut(index) {
            pool.submit<ByteArray> {
                val from = index * BLOCK
                val to = minOf(from + BLOCK, originalSize) - 1
                val data = runCatching { reader.read(from, to) }.getOrElse { reader.read(from, to) }.bytes
                downloaded.incrementAndGet()
                data
            }
        }

        fun block(index: Long): ByteArray {
            val future = synchronized(blocks) {
                val current = load(index)
                for (next in index + 1..index + PREFETCH) {
                    if (next * BLOCK < originalSize) load(next)
                }
                current
            }
            return try {
                future.get()
            } catch (e: ExecutionException) {
                synchronized(blocks) { blocks.remove(index) }
                lastEvent = "error al descargar: ${e.cause?.message}"
                throw IOException(lastEvent, e)
            }
        }
    }

    /** Version para enlaces HTTP que aceptan rangos (Drive, MediaFire, etc.). */
    fun register(client: OkHttpClient, url: String, headers: Headers): String? = register(url) { from, to ->
        val request = Request.Builder().url(url).headers(headers).header("Range", "bytes=$from-$to").build()
        client.newCall(request).execute().use { response ->
            if (response.code != 206) throw IOException("El servidor respondio ${response.code}")
            val total = response.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                ?: throw IOException("Sin tamano total")
            RangeData(response.body.bytes(), total)
        }
    }

    /** Devuelve la URL local, o null si el archivo se puede reproducir tal cual. */
    @Synchronized
    fun register(key: String, reader: RangeReader): String? = try {
        val id = key.hashCode().toUInt().toString(16)
        val source = synchronized(sources) { sources[id] } ?: analyze(reader)
        source?.let {
            val port = startServer().boundPort
            synchronized(sources) {
                sources[id] = it
                // Solo se conservan los dos ultimos para no acumular memoria
                while (sources.size > 2) sources.remove(sources.keys.first())
            }
            lastEvent = "registrado, separacion original: ${it.plan.maxGap / 1048576} MB"
            "http://127.0.0.1:$port/video/$id"
        }
    } catch (e: Exception) {
        lastEvent = "error al registrar: ${e.message}"
        Log.e(TAG, lastEvent, e)
        null
    }

    private fun startServer(): Server {
        server?.takeIf { it.isAlive }?.let { return it }
        PORTS.forEach { port ->
            runCatching { Server(port).also { it.start() } }.getOrNull()?.let {
                server = it
                return it
            }
        }
        throw IOException("No hay puertos libres entre ${PORTS.first} y ${PORTS.last}")
    }

    private fun analyze(reader: RangeReader): Source? {
        var pos = 0L
        var ftyp: ByteArray? = null
        repeat(32) {
            val first = reader.read(pos, pos + 15)
            val head = first.bytes
            val total = first.total
            if (head.size < 8) return null
            val buffer = ByteBuffer.wrap(head)
            val type = String(head, 4, 4, Charsets.ISO_8859_1)
            val size = when (val short = buffer.getInt(0).toLong() and 0xFFFFFFFFL) {
                0L -> total - pos
                1L -> if (head.size >= 16) buffer.getLong(8) else return null
                else -> short
            }
            if (pos == 0L && (type != "ftyp" || size > 1024)) return null
            if (size < 8) return null
            if (pos == 0L) ftyp = reader.read(0, size - 1).bytes
            if (type == "moov") {
                if (size > MAX_MOOV) return null
                val moov = reader.read(pos, pos + size - 1).bytes
                val plan = Mp4Interleaver.build(ftyp ?: return null, moov, MIN_GAP)
                if (plan == null) lastEvent = "no necesita reordenarse"
                return plan?.let { Source(reader, total, it) }
            }
            pos += size
            if (pos >= total) return null
        }
        return null
    }

    private fun respond(session: IHTTPSession): Response {
        if (session.uri == "/stats") {
            val text = "Bloques descargados: ${downloaded.get()}\nUltimo evento: $lastEvent"
            return newFixedLengthResponse(Status.OK, "text/plain; charset=utf-8", text)
        }
        val source = synchronized(sources) { sources[session.uri.removePrefix("/video/")] }
            ?: return newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "No registrado")

        val size = source.plan.size
        val match = session.headers["range"]?.let { Regex("""bytes=(\d+)-(\d*)""").matchEntire(it) }
        val start = match?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val end = match?.groupValues?.get(2)?.toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
        if (start > end) return newFixedLengthResponse(Status.RANGE_NOT_SATISFIABLE, "text/plain", "Rango invalido")

        val body: InputStream = if (session.method == Method.HEAD) {
            ByteArrayInputStream(ByteArray(0))
        } else {
            lastEvent = "sirviendo desde el byte $start"
            VirtualStream(source, start, end)
        }
        val status = if (match != null) Status.PARTIAL_CONTENT else Status.OK
        return newFixedLengthResponse(status, "video/mp4", body, end - start + 1).apply {
            addHeader("Accept-Ranges", "bytes")
            if (match != null) addHeader("Content-Range", "bytes $start-$end/$size")
        }
    }

    /** Lee el archivo reordenado desde [pos] hasta [end]. */
    private class VirtualStream(private val source: Source, private var pos: Long, private val end: Long) : InputStream() {

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos > end) return -1
            if (len == 0) return 0
            val plan = source.plan
            var count = minOf(len.toLong(), end - pos + 1).toInt()

            if (pos < plan.header.size) {
                count = minOf(count, plan.header.size - pos.toInt())
                plan.header.copyInto(b, off, pos.toInt(), pos.toInt() + count)
            } else {
                val found = plan.segments.binarySearchBy(pos) { it.target }
                val segment = plan.segments[if (found >= 0) found else -found - 2]
                val inSegment = pos - segment.target
                val from = segment.source + inSegment
                val block = source.block(from / BLOCK)
                val inBlock = (from % BLOCK).toInt()
                count = minOf(count, (segment.length - inSegment).toInt(), block.size - inBlock)
                if (count <= 0) throw IOException("Datos incompletos")
                block.copyInto(b, off, inBlock, inBlock + count)
            }
            pos += count
            return count
        }
    }
}
