package jp.shapescan

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.abs
import kotlin.math.min

// Restored from ShapeScan 2.0: the flat net with fold lines and face names, on screen and as a PNG.

data class NetPose(val zoom: Float = 1f, val x: Float = 0f, val y: Float = 0f)

object NetDrawing {
    private val colors = intArrayOf(-4395298, -2955265, -5700, -1778184, -3544362, -8243)

    fun png(net: Net): Bitmap {
        val bitmap = Bitmap.createBitmap(2200, 1800, Bitmap.Config.ARGB_8888)
        paint(Canvas(bitmap), net, bitmap.width.toFloat(), bitmap.height.toFloat(), 4.5f)
        return bitmap
    }

    fun paint(canvas: Canvas, net: Net, w: Float, h: Float, density: Float, pose: NetPose = NetPose()) {
        canvas.drawColor(-393990)
        val bounds = net.bounds
        val padding = 28 * density
        val scale = pose.zoom * min((w - padding * 2).coerceAtLeast(1f) / bounds.width, (h - padding * 2).coerceAtLeast(1f) / bounds.height)
        fun x(value: Double) = (w / 2 + pose.x + (value - (bounds.left + bounds.right) / 2) * scale).toFloat()
        fun y(value: Double) = (h / 2 + pose.y + (value - (bounds.top + bounds.bottom) / 2) * scale).toFloat()
        fun Path.trace(points: List<V2>) {
            moveTo(x(points.first().x), y(points.first().y))
            for (p in points.drop(1)) lineTo(x(p.x), y(p.y))
            close()
        }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val paths = net.faces.map { face ->
            Path().apply {
                when (face) {
                    is Polygon -> trace(face.corners)
                    is CircleFace -> addCircle(x(face.center.x), y(face.center.y), (face.radius * scale).toFloat(), Path.Direction.CW)
                    is Sector -> {
                        val steps = (abs(face.angle) * 60).toInt().coerceAtLeast(24)
                        val outer = (0..steps).map { face.point(face.outer, face.start + face.angle * it / steps) }
                        val inner = if (face.inner == 0.0) listOf(face.point(0.0, 0.0))
                        else (steps downTo 0).map { face.point(face.inner, face.start + face.angle * it / steps) }
                        trace(outer + inner)
                    }
                }
            }
        }
        paths.forEachIndexed { i, path ->
            paint.color = colors[i % colors.size]
            paint.style = Paint.Style.FILL
            canvas.drawPath(path, paint)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = 1.65f * density
        paint.color = -14268863
        for (path in paths) canvas.drawPath(path, paint)

        // Fold lines: a wide stroke in the colour of the face that owns them, dashed on top.
        for (fold in net.folds) {
            val owner = net.faces.indexOfFirst { face ->
                face is Polygon && face.edges.any { it == fold || (it.a == fold.b && it.b == fold.a) }
            }.coerceAtLeast(0)
            paint.color = colors[owner % colors.size]
            paint.strokeWidth = 2.6f * density
            canvas.drawLine(x(fold.a.x), y(fold.a.y), x(fold.b.x), y(fold.b.y), paint)
        }
        paint.color = -12424871
        paint.strokeWidth = 1.45f * density
        paint.pathEffect = DashPathEffect(floatArrayOf(5f * density, 4f * density), 0f)
        for (fold in net.folds) canvas.drawLine(x(fold.a.x), y(fold.a.y), x(fold.b.x), y(fold.b.y), paint)
        paint.pathEffect = null

        paint.style = Paint.Style.FILL
        paint.color = -15320269
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        paint.textSize = 13f * density
        for (face in net.faces) {
            val labelWidth = paint.measureText(face.label)
            val available = if (face is Sector) (face.outer - face.inner) * scale * 0.85 else face.bounds.width * scale * 0.85
            if (available >= labelWidth && face.bounds.height * scale > paint.textSize * 1.55) {
                canvas.drawText(face.label, x(face.labelAt.x), y(face.labelAt.y) - (paint.ascent() + paint.descent()) / 2, paint)
            }
        }
    }
}

/** The net, pinch to zoom and drag to move; a new [reset] value puts it back. */
@Composable
fun NetPreview(net: Net, reset: Int, modifier: Modifier = Modifier) {
    var pose by remember(net, reset) { mutableStateOf(NetPose()) }
    Canvas(
        modifier
            .semantics { contentDescription = "展開図。ピンチで拡縮、ドラッグで移動" }
            .pointerInput(net, reset) {
                detectTransformGestures { _, pan, zoom, _ ->
                    pose = NetPose((pose.zoom * zoom).coerceIn(0.5f, 6f), pose.x + pan.x, pose.y + pan.y)
                }
            },
    ) {
        drawIntoCanvas { NetDrawing.paint(it.nativeCanvas, net, size.width, size.height, density, pose) }
    }
}
