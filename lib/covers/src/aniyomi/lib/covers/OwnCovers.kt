package aniyomi.lib.covers

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import keiyoushi.utils.applicationContext
import java.io.File

/**
 * Portadas propias para las entradas sin portada de MyAnimeList: archivo, carpeta, carpeta con ramas y disco.
 *
 * La app solo carga portadas desde http(s) o un archivo local, así que el dibujo ([CoverArt]) se pinta la
 * primera vez que hace falta y se guarda como PNG. Se devuelve siempre una imagen (nunca una portada vacía),
 * porque la app ignora una vacía y conservaría la anterior, por ejemplo la de MyAnimeList ya quitada.
 */
object OwnCovers {
    // Subir VERSION si cambia el dibujo o la paleta: cambia el nombre del archivo y la app no reutiliza
    // la portada anterior desde su caché de imágenes.
    private const val VERSION = 2
    private const val WIDTH = 300
    private const val HEIGHT = 450

    @Synchronized
    fun url(kind: CoverKind, palette: CoverPalette): String? = try {
        val dir = File(applicationContext.filesDir, "own_covers").apply { mkdirs() }
        val name = "${kind.name.lowercase()}_${palette.id}_v$VERSION.png"
        val file = File(dir, name)
        if (!file.exists() || file.length() == 0L) {
            // Se escribe a un archivo temporal y se renombra: nunca queda una imagen a medias.
            val tmp = File(dir, "$name.tmp")
            val bitmap = render(kind, palette)
            tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            tmp.renameTo(file)
        }
        if (file.exists()) "file://${file.absolutePath}" else null
    } catch (e: Exception) {
        null
    }

    private fun render(kind: CoverKind, palette: CoverPalette): Bitmap {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val scale = WIDTH.toFloat() / CoverArt.UNITS_WIDTH
        canvas.scale(scale, scale)
        CoverArt.draw(AndroidCoverCanvas(canvas), kind, palette)
        return bitmap
    }

    private class AndroidCoverCanvas(private val canvas: Canvas) : CoverCanvas {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun roundRect(x: Int, y: Int, width: Int, height: Int, radius: Int, color: Int) {
            paint.style = Paint.Style.FILL
            paint.color = color
            val rect = RectF(x.toFloat(), y.toFloat(), (x + width).toFloat(), (y + height).toFloat())
            canvas.drawRoundRect(rect, radius.toFloat(), radius.toFloat(), paint)
        }

        override fun circle(cx: Int, cy: Int, radius: Int, color: Int) {
            paint.style = Paint.Style.FILL
            paint.color = color
            canvas.drawCircle(cx.toFloat(), cy.toFloat(), radius.toFloat(), paint)
        }

        override fun fillPath(color: Int, build: CoverPath.() -> Unit) {
            paint.style = Paint.Style.FILL
            paint.color = color
            canvas.drawPath(AndroidCoverPath().apply(build).path, paint)
        }

        override fun strokePath(color: Int, width: Int, build: CoverPath.() -> Unit) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = width.toFloat()
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            paint.color = color
            canvas.drawPath(AndroidCoverPath().apply(build).path, paint)
        }
    }

    private class AndroidCoverPath : CoverPath {
        val path = Path()

        override fun moveTo(x: Int, y: Int) = path.moveTo(x.toFloat(), y.toFloat())

        override fun lineTo(x: Int, y: Int) = path.lineTo(x.toFloat(), y.toFloat())

        override fun arcTo(left: Int, top: Int, right: Int, bottom: Int, startAngle: Int, sweepAngle: Int) = path.arcTo(
            RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()),
            startAngle.toFloat(),
            sweepAngle.toFloat(),
        )

        override fun close() = path.close()
    }
}
