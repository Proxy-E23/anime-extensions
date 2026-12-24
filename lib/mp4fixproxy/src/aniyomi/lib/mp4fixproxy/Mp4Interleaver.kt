package aniyomi.lib.mp4fixproxy

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs

/** Trozo de datos: donde va en el archivo nuevo y donde esta en el original. */
class Segment(val target: Long, val source: Long, val length: Int)

class Plan(val header: ByteArray, val segments: List<Segment>, val size: Long, val maxGap: Long)

/**
 * Arma un MP4 con las pistas intercaladas sin recodificar: divide cada pista en
 * trozos de medio segundo, los ordena por tiempo y reescribe el indice (stsc y co64).
 */
object Mp4Interleaver {

    private const val CHUNK_SECONDS = 0.5
    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl")

    private class Box(val type: String, val start: Int, val body: Int, val end: Int)

    private class Chunk(val track: Int, val time: Double, val source: Long, val description: Int) {
        var length = 0
        var samples = 0
        var target = 0L
    }

    private class Track(val handler: String, val chunks: List<Chunk>)

    /** Devuelve null si el archivo no se puede procesar o si la separacion es menor que [minGap]. */
    fun build(ftyp: ByteArray, moov: ByteArray, minGap: Long): Plan? {
        val root = boxes(moov, 0, moov.size).singleOrNull() ?: return null
        val children = boxes(moov, root.body, root.end)
        if (children.any { it.type == "mvex" }) return null
        val tracks = children.filter { it.type == "trak" }
            .mapIndexed { index, trak -> readTrack(moov, trak, index) ?: return null }

        val video = tracks.firstOrNull { it.handler == "vide" } ?: return null
        val audio = tracks.firstOrNull { it.handler == "soun" } ?: return null
        val gap = maxGap(video.chunks, audio.chunks)
        if (gap < minGap) return null

        val ordered = tracks.flatMap { it.chunks }.sortedWith(compareBy<Chunk>({ it.time }, { it.track }))
        val dataSize = ordered.sumOf { it.length.toLong() }

        // El tamano del indice no depende de las posiciones: se calcula primero para saber donde empiezan los datos
        val headerSize = ftyp.size + rebuild(moov, root, tracks, intArrayOf(0)).size + 16
        var target = headerSize.toLong()
        ordered.forEach {
            it.target = target
            target += it.length
        }

        val header = ByteArrayOutputStream().apply {
            write(ftyp)
            write(rebuild(moov, root, tracks, intArrayOf(0)))
            write(ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray()).putLong(dataSize + 16).array())
        }.toByteArray()

        return Plan(header, ordered.map { Segment(it.target, it.source, it.length) }, target, gap)
    }

    private fun boxes(data: ByteArray, from: Int, to: Int): List<Box> {
        val list = mutableListOf<Box>()
        var pos = from
        while (pos + 8 <= to) {
            val size = ByteBuffer.wrap(data, pos, 4).int
            if (size < 8 || size > to - pos) break
            list += Box(String(data, pos + 4, 4, Charsets.ISO_8859_1), pos, pos + 8, pos + size)
            pos += size
        }
        return list
    }

    private fun child(data: ByteArray, parent: Box, type: String) = boxes(data, parent.body, parent.end).find { it.type == type }

    private fun readTrack(data: ByteArray, trak: Box, index: Int): Track? {
        val buffer = ByteBuffer.wrap(data)
        fun int(at: Int) = buffer.getInt(at)
        fun uint(at: Int) = int(at).toLong() and 0xFFFFFFFFL

        val mdia = child(data, trak, "mdia") ?: return null
        val hdlr = child(data, mdia, "hdlr") ?: return null
        val mdhd = child(data, mdia, "mdhd") ?: return null
        val stbl = child(data, child(data, mdia, "minf") ?: return null, "stbl") ?: return null
        val stts = child(data, stbl, "stts") ?: return null
        val stsc = child(data, stbl, "stsc") ?: return null
        val stsz = child(data, stbl, "stsz") ?: return null
        val stco = child(data, stbl, "stco")
        val offsets = stco ?: child(data, stbl, "co64") ?: return null

        val handler = String(data, hdlr.body + 8, 4, Charsets.ISO_8859_1)
        val timescale = uint(mdhd.body + if (data[mdhd.body].toInt() == 1) 20 else 12).toDouble()
        val fixedSize = int(stsz.body + 4)
        val sampleCount = int(stsz.body + 8)

        var sample = 0
        var time = 0L
        var timeEntry = 0
        var leftInEntry = 0
        var delta = 0L
        var mapEntry = 0
        val mapCount = int(stsc.body + 4)
        val chunks = mutableListOf<Chunk>()

        for (chunk in 0 until int(offsets.body + 4)) {
            while (mapEntry + 1 < mapCount && uint(stsc.body + 8 + (mapEntry + 1) * 12) <= chunk + 1) mapEntry++
            val perChunk = int(stsc.body + 12 + mapEntry * 12)
            val description = int(stsc.body + 16 + mapEntry * 12)
            var source = if (stco != null) uint(offsets.body + 8 + chunk * 4) else buffer.getLong(offsets.body + 8 + chunk * 8)
            var current: Chunk? = null
            var bucket = -1L
            repeat(perChunk) {
                if (sample >= sampleCount) return@repeat
                while (leftInEntry == 0) {
                    if (timeEntry >= int(stts.body + 4)) return null
                    leftInEntry = int(stts.body + 8 + timeEntry * 8)
                    delta = uint(stts.body + 12 + timeEntry * 8)
                    timeEntry++
                }
                val length = if (fixedSize != 0) fixedSize else int(stsz.body + 12 + sample * 4)
                val seconds = time / timescale
                if (current == null || (seconds / CHUNK_SECONDS).toLong() != bucket) {
                    bucket = (seconds / CHUNK_SECONDS).toLong()
                    current = Chunk(index, seconds, source, description).also { chunks += it }
                }
                current!!.length += length
                current!!.samples++
                source += length
                time += delta
                leftInEntry--
                sample++
            }
        }
        return Track(handler, chunks)
    }

    private fun maxGap(video: List<Chunk>, audio: List<Chunk>): Long {
        var j = 0
        var gap = 0L
        video.forEach { v ->
            while (j + 1 < audio.size && audio[j + 1].time <= v.time) j++
            if (audio.isNotEmpty()) gap = maxOf(gap, abs(v.source - audio[j].source))
        }
        return gap
    }

    private fun box(type: String, body: ByteArray): ByteArray = ByteBuffer.allocate(body.size + 8).putInt(body.size + 8).put(type.toByteArray(Charsets.ISO_8859_1)).put(body).array()

    private fun rebuild(data: ByteArray, box: Box, tracks: List<Track>, next: IntArray): ByteArray {
        if (box.type !in CONTAINERS) return data.copyOfRange(box.start, box.end)
        // Las pistas se reconstruyen en orden: next apunta a la siguiente
        val track = if (box.type == "stbl") tracks[next[0]++] else null
        val body = ByteArrayOutputStream()
        boxes(data, box.body, box.end).forEach { child ->
            body.write(
                when {
                    track != null && child.type == "stsc" -> stsc(track.chunks)
                    track != null && (child.type == "stco" || child.type == "co64") -> co64(track.chunks)
                    else -> rebuild(data, child, tracks, next)
                },
            )
        }
        return box(box.type, body.toByteArray())
    }

    private fun stsc(chunks: List<Chunk>): ByteArray {
        val entries = chunks.indices.filter {
            it == 0 || chunks[it].samples != chunks[it - 1].samples || chunks[it].description != chunks[it - 1].description
        }
        val buffer = ByteBuffer.allocate(8 + entries.size * 12).putInt(0).putInt(entries.size)
        entries.forEach { buffer.putInt(it + 1).putInt(chunks[it].samples).putInt(chunks[it].description) }
        return box("stsc", buffer.array())
    }

    private fun co64(chunks: List<Chunk>): ByteArray {
        val buffer = ByteBuffer.allocate(8 + chunks.size * 8).putInt(0).putInt(chunks.size)
        chunks.forEach { buffer.putLong(it.target) }
        return box("co64", buffer.array())
    }
}
