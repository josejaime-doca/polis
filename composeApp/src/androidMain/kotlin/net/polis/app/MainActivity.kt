package net.polis.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.polis.core.Chunks
import net.polis.core.LocalFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity(), PlatformActions {
    private var pending: CompletableDeferred<Uri?>? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pending?.complete(uri)
    }
    private val timeFormat = SimpleDateFormat("dd/MM/yy HH:mm", Locale("es", "ES"))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val node = (application as PolisApplication).node
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        setContent {
            val nav = remember { Navigator() }
            BackHandler(enabled = nav.canGoBack) { nav.back() }
            PolisApp(node, this, nav, dark)
        }
    }

    override suspend fun pickFile(): LocalFile? {
        val deferred = CompletableDeferred<Uri?>()
        pending = deferred
        picker.launch(arrayOf("image/*", "video/*", "application/pdf", "application/*", "text/*"))
        val uri = deferred.await() ?: return null
        return withContext(Dispatchers.IO) {
            var name = "archivo"
            var size = -1L
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
                }
            }
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            val kind = Chunks.kindOf(mime)
            require(size <= kind.maxBytes) { "Máximo ${kind.maxBytes / (1024 * 1024)} MB para un ${kind.label}" }
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("No se pudo leer el archivo")
            LocalFile(name, mime, bytes)
        }
    }

    override fun openFile(name: String, mime: String, bytes: ByteArray) {
        val dir = File(cacheDir, "shared").apply { mkdirs() }
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "archivo" }
        val f = File(dir, safe).apply { writeBytes(bytes) }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(intent, name)) }
            .onFailure { Toast.makeText(this, "No hay ninguna app para abrir este archivo", Toast.LENGTH_SHORT).show() }
    }

    override fun copyText(text: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Polis", text))
        Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show()
    }

    override fun shareText(text: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Compartir invitación"))
    }

    override fun decodeImage(bytes: ByteArray): ImageBitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }.getOrNull()

    override fun formatTime(millis: Long): String = timeFormat.format(Date(millis))
}
