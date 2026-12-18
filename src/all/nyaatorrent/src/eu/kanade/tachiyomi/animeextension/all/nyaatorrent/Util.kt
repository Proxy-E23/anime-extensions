package eu.kanade.tachiyomi.animeextension.all.nyaatorrent

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.cancellation.CancellationException

internal val whitespaceRegex = Regex("""\s+""")

// Ejecuta el bloque y devuelve null si falla, pero deja pasar la cancelación de la corrutina.
internal inline fun <T> tryOrNull(block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

// Veces que se repite una petición si el sitio responde "demasiadas peticiones" (429) o "no disponible" (503).
private const val MAX_RETRIES = 2
private const val DEFAULT_RETRY_PAUSE_MS = 1500L
private const val MAX_RETRY_PAUSE_MS = 10_000L

/**
 * Se adapta al sitio: mientras todo va bien, deja pasar las peticiones en paralelo; en cuanto el sitio
 * responde "demasiadas peticiones" ([markThrottled]), durante [throttleMs] las peticiones nuevas pasan
 * de una en una. Así, si el sitio tolera menos peticiones simultáneas de las previstas, no se pierden datos.
 */
internal class RequestGate(
    private val clock: () -> Long = System::currentTimeMillis,
    private val throttleMs: Long = 120_000L,
) {
    @Volatile
    private var throttledUntil = 0L
    private val lock = ReentrantLock()

    val isThrottled: Boolean get() = clock() < throttledUntil

    fun markThrottled() {
        throttledUntil = clock() + throttleMs
    }

    fun <T> run(block: () -> T): T = if (isThrottled) lock.withLock(block) else block()
}

/**
 * Ejecuta la petición y, si el sitio responde 429 o 503, espera y la repite (hasta [MAX_RETRIES] veces).
 * La pausa es el "Retry-After" que mande el sitio o, si no manda ninguno, 1,5 s y luego 3 s.
 * Con [gate], además avisa al "semáforo" de que el sitio está saturado y respeta sus turnos.
 *
 * Devuelve la respuesta correcta (quien llama debe cerrarla, por ejemplo con `use`) o null si al final
 * sigue fallando; en ese caso ya está cerrada. Un error de red lanza su excepción de siempre.
 */
internal fun OkHttpClient.executeWithRetry(
    request: Request,
    gate: RequestGate? = null,
    pause: (Long) -> Unit = { Thread.sleep(it) },
): Response? {
    var attempt = 0
    while (true) {
        val response = if (gate != null) gate.run { newCall(request).execute() } else newCall(request).execute()
        if (response.isSuccessful) return response
        val retryable = response.code == 429 || response.code == 503
        if (retryable) gate?.markThrottled()
        val pauseMs = response.header("Retry-After")?.trim()?.toLongOrNull()
            ?.let { (it * 1000).coerceIn(0L, MAX_RETRY_PAUSE_MS) }
            ?: (DEFAULT_RETRY_PAUSE_MS * (attempt + 1))
        response.close()
        if (!retryable || attempt >= MAX_RETRIES) return null
        pause(pauseMs)
        attempt++
    }
}

/**
 * Como `map`, pero procesa hasta [maxConcurrent] elementos a la vez y devuelve los resultados en el mismo
 * orden que la lista. Con 1 (o con 0 o 1 elementos) se comporta exactamente como un `map` normal.
 * Si [transform] lanza una excepción, se propaga la de ese elemento.
 */
internal fun <A, B> List<A>.mapParallel(maxConcurrent: Int, transform: (A) -> B): List<B> {
    if (size <= 1 || maxConcurrent <= 1) return map(transform)
    val pool = Executors.newFixedThreadPool(minOf(maxConcurrent, size))
    try {
        val futures = map { item -> pool.submit<B> { transform(item) } }
        return futures.map { future ->
            try {
                future.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
    } finally {
        pool.shutdownNow()
    }
}
