package aniyomi.lib.covers

// Dibujo de las portadas propias, independiente de Android: solo describe formas sobre una cuadrícula de
// 130 x 195 unidades (proporción 2:3). OwnCovers lo pinta con Canvas y lo guarda como PNG.

enum class CoverKind { FILE, FOLDER, TREE, DISK }

// Todas las extensiones usan el mismo dibujo; solo cambia la paleta de cada servicio.
// [id] forma parte del nombre del archivo guardado.
class CoverPalette(val id: String, val bg: Int, val main: Int, val accent: Int, val detail: Int = bg) {
    companion object {
        val MEDIAFIRE = CoverPalette("mediafire", 0xFF1F62B8.toInt(), 0xFFFFFFFF.toInt(), 0xFFBCD6F5.toInt())
        val GOFILE = CoverPalette("gofile", 0xFF2B303A.toInt(), 0xFFFFFFFF.toInt(), 0xFFF2B84B.toInt())
        val DRIME = CoverPalette("drime", 0xFF12715A.toInt(), 0xFFFFFFFF.toInt(), 0xFFB9E6D6.toInt())
        val MEGA = CoverPalette("mega", 0xFFB5292F.toInt(), 0xFFFFFFFF.toInt(), 0xFFF0C2C4.toInt())
        val TRANSFER = CoverPalette("transfer", 0xFF1F2A44.toInt(), 0xFFFFFFFF.toInt(), 0xFF6CB6FF.toInt())
        val GDRIVE = CoverPalette("gdrive", 0xFF4285F4.toInt(), 0xFFFFFFFF.toInt(), 0xFFF4B400.toInt(), 0xFF0F9D58.toInt())
    }
}

internal interface CoverPath {
    fun moveTo(x: Int, y: Int)
    fun lineTo(x: Int, y: Int)

    /** Arco dentro del óvalo (left, top, right, bottom). Los ángulos van en grados, en sentido horario desde las 3 en punto. */
    fun arcTo(left: Int, top: Int, right: Int, bottom: Int, startAngle: Int, sweepAngle: Int)
    fun close()
}

internal interface CoverCanvas {
    fun roundRect(x: Int, y: Int, width: Int, height: Int, radius: Int, color: Int)
    fun circle(cx: Int, cy: Int, radius: Int, color: Int)
    fun fillPath(color: Int, build: CoverPath.() -> Unit)
    fun strokePath(color: Int, width: Int, build: CoverPath.() -> Unit)
}

internal object CoverArt {
    const val UNITS_WIDTH = 130
    const val UNITS_HEIGHT = 195

    private fun CoverPath.polygon(vararg xy: Int) {
        moveTo(xy[0], xy[1])
        for (i in 2 until xy.size step 2) lineTo(xy[i], xy[i + 1])
        close()
    }

    fun draw(c: CoverCanvas, kind: CoverKind, p: CoverPalette) {
        c.fillPath(p.bg) { polygon(0, 0, UNITS_WIDTH, 0, UNITS_WIDTH, UNITS_HEIGHT, 0, UNITS_HEIGHT) }
        when (kind) {
            CoverKind.FILE -> {
                c.roundRect(38, 62, 56, 70, 4, p.main)
                c.fillPath(p.bg) { polygon(76, 62, 94, 62, 94, 80) }
                c.fillPath(p.accent) { polygon(76, 62, 94, 80, 80, 80, 76, 76) }
                c.fillPath(p.detail) { polygon(56, 90, 56, 118, 78, 104) }
            }

            CoverKind.FOLDER -> {
                c.fillPath(p.accent) {
                    moveTo(26, 84)
                    lineTo(26, 70)
                    arcTo(26, 64, 38, 76, 180, 90)
                    lineTo(55, 64)
                    lineTo(64, 74)
                    lineTo(98, 74)
                    arcTo(92, 74, 104, 86, 270, 90)
                    lineTo(104, 84)
                    close()
                }
                c.roundRect(26, 80, 78, 54, 6, p.main)
            }

            CoverKind.TREE -> {
                c.roundRect(43, 50, 18, 9, 3, p.accent)
                c.roundRect(43, 55, 44, 26, 4, p.main)
                c.strokePath(p.main, 3) {
                    moveTo(65, 81)
                    lineTo(65, 98)
                    moveTo(33, 98)
                    lineTo(97, 98)
                    moveTo(33, 98)
                    lineTo(33, 112)
                    moveTo(97, 98)
                    lineTo(97, 112)
                }
                c.roundRect(11, 111, 18, 9, 3, p.accent)
                c.roundRect(11, 116, 44, 26, 4, p.main)
                c.roundRect(75, 111, 18, 9, 3, p.accent)
                c.roundRect(75, 116, 44, 26, 4, p.main)
            }

            CoverKind.DISK -> {
                c.roundRect(22, 72, 86, 56, 8, p.main)
                c.roundRect(34, 84, 62, 6, 3, p.bg)
                c.circle(38, 112, 4, p.accent)
                c.strokePath(p.bg, 2) {
                    moveTo(66, 108)
                    lineTo(96, 108)
                    moveTo(66, 114)
                    lineTo(96, 114)
                    moveTo(66, 120)
                    lineTo(96, 120)
                }
                c.roundRect(34, 128, 12, 5, 2, p.accent)
                c.roundRect(84, 128, 12, 5, 2, p.accent)
            }
        }
    }
}
