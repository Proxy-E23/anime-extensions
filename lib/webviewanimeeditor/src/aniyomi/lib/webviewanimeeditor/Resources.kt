package aniyomi.lib.webviewanimeeditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import java.io.ByteArrayOutputStream

private const val ICON_SIZE = 96

// Los archivos de assets viajan dentro del APK de cada extensión
internal fun asset(name: String): String {
    val path = "assets/webviewanimeeditor/$name"
    val stream = checkNotNull(WebAnimeEditor::class.java.classLoader?.getResourceAsStream(path)) { "falta $path" }
    return stream.bufferedReader().use { it.readText() }
}

// El icono se toma de la extensión instalada; si no se puede, la página sigue sin él
internal fun iconDataUri(context: Context, packageName: String): String? = runCatching {
    val drawable = context.packageManager.getApplicationIcon(packageName)
    val bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
    drawable.setBounds(0, 0, ICON_SIZE, ICON_SIZE)
    drawable.draw(Canvas(bitmap))
    val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    "data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
}.getOrNull()
