package jp.shapescan

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/** One photo's camera as the Mac estimated it; [used] is false for photos it left out of the 3D shape. */
data class MacView(val slot: Int, val camera: CameraView, val used: Boolean)

/** /api/v3/reconstruct: the nearest of the five solids, where each sits, every photo's camera and the 3D shape. */
class Reconstruction(
    val kind: ShapeKind,
    val shapes: Map<ShapeKind, ShapeParameters>,
    val placements: Map<ShapeKind, Placement>,
    val views: List<MacView>,
    val modelToWorld: ModelToWorld,
    val vertices: FloatArray,
    val faces: IntArray,
    /** The Mac keeps the scan under this id, to place the solid on one more photo (/api/v3/locate). */
    val scene: String?,
)

/** A new photo's camera, found by the Mac; [score] is how well the 3D shape's outline covers the photo's (0-1). */
class Located(val camera: CameraView, val score: Double)

class MacError(message: String) : Exception(message)

/** What the user can do about each way talking to the Mac fails. */
fun describe(e: Throwable): String = when (e) {
    is MacError -> e.message.orEmpty()
    is SocketTimeoutException -> "Macからの応答がありません（timeout）。Macのターミナルに「受信」「完了」が出ているか確認してください。"
    is ConnectException, is NoRouteToHostException, is UnknownHostException ->
        "Macに接続できません。IPアドレス、スマホとMacが同じWi-Fiか、Macで start.command が動いているか確認してください。"
    else -> e.message ?: e.javaClass.simpleName
}

object MacApi {
    const val PORT = 8766

    suspend fun health(host: String): String {
        val (code, text) = request("http://${host.trim()}:$PORT/", null)
        if (code != 200) throw MacError("HTTP $code")
        return runCatching { JSONObject(text).optString("status", "接続OK") }.getOrDefault("接続OK")
    }

    /** [photos] and [tilts] by 30-degree slot; tilt is the camera's pitch below horizontal in degrees. */
    suspend fun reconstruct(host: String, photos: List<ByteArray?>, tilts: List<Double?>): Reconstruction {
        val images = JSONArray()
        photos.forEach { images.put(if (it == null) JSONObject.NULL else Base64.encodeToString(it, Base64.NO_WRAP)) }
        val body = JSONObject().put("images", images)
        if (photos.indices.all { photos[it] == null || tilts[it] != null }) { // the Mac needs a tilt for every photo
            body.put("tilt", JSONArray(tilts.map { it ?: JSONObject.NULL }))
        }
        val (code, text) = request("http://${host.trim()}:$PORT/api/v3/reconstruct", body.toString())
        if (code == 404) throw MacError("Mac側のサーバーが古いため、ShapeScan Mac 3.0 以降に更新してください。")
        val json = runCatching { JSONObject(text) }.getOrNull() ?: throw MacError("Macの応答を読めません（HTTP $code）。")
        if (code != 200) throw MacError(json.optString("error", "HTTP $code"))
        return parse(json)
    }

    /** Camera of one more photo of the scanned object. [heading]: degrees round it, as the orbit's slots. */
    suspend fun locate(host: String, scene: String, photo: ByteArray, tilt: Double, heading: Double?): Located {
        val body = JSONObject()
            .put("scene_id", scene)
            .put("image", Base64.encodeToString(photo, Base64.NO_WRAP))
            .put("tilt", tilt)
            .put("heading", heading ?: JSONObject.NULL)
        val (code, text) = request("http://${host.trim()}:$PORT/api/v3/locate", body.toString())
        if (code == 404) throw MacError("Mac側のサーバーが古いため、ShapeScan Mac 3.2 以降に更新してください。")
        val json = runCatching { JSONObject(text) }.getOrNull() ?: throw MacError("Macの応答を読めません（HTTP $code）。")
        if (code != 200) throw MacError(json.optString("error", "HTTP $code"))
        val view = json.getJSONObject("view")
        return Located(camera(view, view.getDouble("elevation")), view.getDouble("score"))
    }

    private fun camera(o: JSONObject, elevation: Double): CameraView {
        val offset = o.getJSONArray("offset")
        return CameraView(
            o.getDouble("theta"), o.optDouble("elevation", elevation), o.getDouble("scale"), o.getDouble("focal"),
            offset.getDouble(0), offset.getDouble(1),
        )
    }

    /** Blocking HTTP on the IO pool; cancelling the coroutine disconnects, which ends a pending read. */
    private suspend fun request(url: String, body: String?): Pair<Int, String> = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        val cancel = coroutineContext.job.invokeOnCompletion { connection.disconnect() }
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 180_000 // the Mac takes seconds, a minute on hard photos
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            val stream = if (code < 400) connection.inputStream else connection.errorStream
            code to (stream?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally {
            cancel.dispose()
            connection.disconnect()
        }
    }

    internal fun parse(json: JSONObject): Reconstruction {
        val mesh = json.getJSONObject("mesh")
        val v = mesh.getJSONArray("vertices")
        val vertices = FloatArray(v.length() * 3)
        for (i in 0 until v.length()) {
            val p = v.getJSONArray(i)
            for (k in 0..2) vertices[3 * i + k] = p.getDouble(k).toFloat()
        }
        val f = mesh.getJSONArray("faces")
        val faces = IntArray(f.length() * 3)
        for (i in 0 until f.length()) {
            val t = f.getJSONArray(i)
            for (k in 0..2) faces[3 * i + k] = t.getInt(k)
        }
        val overlay = json.getJSONObject("overlay")
        val elevation = overlay.getDouble("elevation")
        val m2w = overlay.getJSONObject("model_to_world")
        val c = m2w.getJSONArray("center")
        val views = overlay.getJSONArray("views").let { array ->
            List(array.length()) { i ->
                val o = array.getJSONObject(i)
                MacView(o.getInt("slot"), camera(o, elevation), o.getBoolean("used"))
            }
        }
        val solids = overlay.getJSONObject("solids")
        val shapes = mutableMapOf<ShapeKind, ShapeParameters>()
        val placements = mutableMapOf<ShapeKind, Placement>()
        for (kind in ShapeKind.entries) {
            if (!solids.has(kind.name)) continue
            val o = solids.getJSONObject(kind.name)
            val dims = o.getJSONArray("dimensions")
            val shape = kind.parameters(List(dims.length()) { dims.getDouble(it) }) ?: continue
            val center = o.getJSONArray("center")
            val range = o.getJSONArray("y_range")
            val corners = o.optJSONArray("corners")?.let { a -> List(a.length()) { V2(a.getJSONArray(it).getDouble(0), a.getJSONArray(it).getDouble(1)) } }
            shapes[kind] = shape
            placements[kind] = Placement(
                center.getDouble(0), center.getDouble(1), range.getDouble(0), range.getDouble(1),
                o.optDouble("yaw", 0.0), corners.orEmpty(),
            )
        }
        val kind = ShapeKind.valueOf(json.getString("kind")).takeIf { it in shapes } ?: shapes.keys.first()
        return Reconstruction(
            kind, shapes, placements, views,
            ModelToWorld(V3(c.getDouble(0), c.getDouble(1), c.getDouble(2)), m2w.getDouble("scale")),
            vertices, faces, json.optString("scene_id").ifEmpty { null },
        )
    }
}
