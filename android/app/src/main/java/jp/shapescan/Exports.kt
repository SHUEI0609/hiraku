package jp.shapescan

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream

// Restored from ShapeScan 2.0: the shape as JSON (same format, so 2.0 files open), the net as PNG and sharing it.

data class Project(val shape: ShapeParameters, val estimated: Boolean)

object Exports {
    private const val DAY_MS = 24L * 60 * 60 * 1000

    fun json(project: Project): String {
        val json = JSONObject()
            .put("format", "shapescan")
            .put("schema", 1)
            .put("shape", project.shape.kind.name)
            .put("dimensions", JSONArray(project.shape.values))
            .put("unit", "relative")
            .put("estimated", project.estimated)
        (project.shape as? ShapeParameters.Cone)?.let { json.put("pointAtTop", it.pointAtTop) }
        return json.toString(2)
    }

    fun load(resolver: ContentResolver, uri: Uri): Project {
        val bytes = requireNotNull(resolver.openInputStream(uri)).use { stream ->
            val buffer = ByteArray(65537)
            var size = 0
            while (size < buffer.size) {
                val read = stream.read(buffer, size, buffer.size - size)
                if (read <= 0) break
                size += read
            }
            require(size < buffer.size) // a shape file is small; refuse anything else
            buffer.copyOf(size)
        }
        val json = JSONObject(bytes.decodeToString())
        require(json.getString("format") == "shapescan" && json.getInt("schema") == 1 && json.getString("unit") == "relative")
        val kind = ShapeKind.valueOf(json.getString("shape"))
        val array = json.getJSONArray("dimensions")
        val shape = requireNotNull(kind.parameters(List(array.length()) { array.getDouble(it) }))
        val oriented = if (shape is ShapeParameters.Cone) shape.copy(pointAtTop = json.optBoolean("pointAtTop", true)) else shape
        return Project(oriented, json.getBoolean("estimated"))
    }

    fun png(net: Net, stream: OutputStream) {
        val bitmap = NetDrawing.png(net)
        try {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        } finally {
            bitmap.recycle()
        }
    }

    /** A share intent for the net as PNG, through the app's FileProvider; day-old files are cleared first. */
    fun sharePng(context: Context, net: Net): Intent {
        val folder = File(context.cacheDir, "exports")
        folder.mkdirs()
        folder.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > DAY_MS }?.forEach { it.delete() }
        val file = File.createTempFile("shapescan-net-", ".png", folder)
        file.outputStream().use { png(net, it) }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".exports", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
