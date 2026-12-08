package jp.shapescan

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// Colours of ShapeScan 2.0's model view.
private val BORDER = Color(0xFF16191C)
private val FILLS = listOf(Color(0xFFC5CFD8), Color(0xFFB9C4CE), Color(0xFFD2DAE2))
private val FLAT = Color(0xFFC6D0D9)

/** Where the solid stands on a photo: that photo's camera and the Mac's placement. */
class PhotoAnchor(val photo: ImageBitmap, val camera: CameraView, val modelToWorld: ModelToWorld, val placement: Placement)

/** The Mac's 3D shape, drawn behind the solid in the turnable view. */
class MeshModel(val vertices: FloatArray, val faces: IntArray)

private val UP = V3(0.0, 1.0, 0.0)

private fun horizontal(v: V3) = V3(v.x, 0.0, v.z).let { if (it.length() < 1e-9) V3(0.0, 0.0, 1.0) else it.unit() }

/** [v] turned by [angle] about the unit [axis] (right-handed, Rodrigues). */
private fun rotate(v: V3, axis: V3, angle: Double): V3 =
    v * cos(angle) + (axis cross v) * sin(angle) + axis * ((axis dot v) * (1 - cos(angle)))

private fun smooth(t: Double) = t.coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }

/**
 * The solid opening into its net. On a photo it starts sitting on the object, seen by that photo's camera;
 * without one it is a turnable model. Either way it eases into the face-on net as it opens.
 */
@Composable
fun UnfoldView(
    shape: ShapeParameters,
    opening: Float,
    anchor: PhotoAnchor?,
    mesh: MeshModel?,
    placement: Placement?,
    modifier: Modifier = Modifier,
) {
    var turn by remember(anchor?.photo) { mutableStateOf(Offset.Zero) } // drag: turn the model, as in 2.0
    val toward = anchor?.let { it.modelToWorld.model(it.camera.position()) } ?: V3(0.0, 0.0, 3.0)
    val where = anchor?.placement ?: placement ?: Placement.standing(1.0)
    val pose = remember(shape, where, toward) { Overlay.pose(shape, where, toward) }
    val flatBounds = remember(pose) {
        Bounds.of(pose.unfolding.scene(1.0).panels.flatMap { it.points }.map(pose.flat))
    }
    val description = if (anchor != null) "しゃしんに かさねた かたち。ゆびで うごかすと むきが かわるよ" else if (opening > 0.99f) "ひらいた てんかいず" else "ひらいている かたち"
    Canvas(
        modifier
            .semantics { contentDescription = description }
            .pointerInput(anchor == null) {
                // Up/down stops where the tilt does (photo: +-1.05 rad at 0.008 per px; 3D: 0.45 + [-0.65, 0.95]).
                val (low, high) = if (anchor != null) -131f to 131f else -65f to 95f
                detectDragGestures { change, drag ->
                    change.consume()
                    turn = Offset(turn.x + drag.x, (turn.y + drag.y).coerceIn(low, high))
                }
            },
    ) {
        val open = opening.toDouble()
        val ease = smooth((open - 0.35) / 0.65) // opens in place first, then glides to the face-on net
        // Face-on net: 82% of the view, centred, like 2.0.
        val fit = min(size.width * 0.82 / flatBounds.width, size.height * 0.82 / flatBounds.height)
        fun faceOn(p: V3): Offset {
            val f = pose.flat(p)
            return Offset(
                (size.width / 2 + (f.x - (flatBounds.left + flatBounds.right) / 2) * fit).toFloat(),
                (size.height / 2 + (f.y - (flatBounds.top + flatBounds.bottom) / 2) * fit).toFloat(),
            )
        }
        val project: (V3) -> Pair<Offset, Double> // model coordinates -> screen, depth
        if (anchor != null) {
            // The photo, fitted, fading as the net takes over.
            val scale = min(size.width / anchor.photo.width, size.height / anchor.photo.height)
            val w = anchor.photo.width * scale
            val h = anchor.photo.height * scale
            val left = (size.width - w) / 2
            val top = (size.height - h) / 2
            drawImage(
                anchor.photo, dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                dstSize = IntSize(w.roundToInt(), h.roundToInt()), alpha = (1f - 0.79f * opening).coerceIn(0f, 1f),
            )
            // Dragged: the model turns about its own centre (sideways about the vertical, up/down toward the camera).
            val centre = V3(where.centerX, (where.bottom + where.top) / 2, where.centerZ)
            val right = UP cross horizontal(toward - centre)
            val yaw = turn.x * 0.008
            val pitch = (turn.y * 0.008).coerceIn(-1.05, 1.05)
            project = { m ->
                val turned = centre + rotate(rotate(m - centre, UP, yaw), right, pitch)
                val s = anchor.camera.project(anchor.modelToWorld.world(turned))
                Offset(left + (s.x * h).toFloat(), top + (s.y * h).toFloat()) to s.depth
            }
        } else {
            // Turnable model: orthographic, from above at an angle, fitted to the closed solid.
            val yaw = 0.6 + turn.x * 0.01
            val pitch = (0.45 + turn.y * 0.01).coerceIn(-0.2, 1.4)
            fun rotate(m: V3): V3 {
                val x = m.x * cos(yaw) - m.z * sin(yaw)
                val z = m.x * sin(yaw) + m.z * cos(yaw)
                return V3(x, m.y * cos(pitch) - z * sin(pitch), m.y * sin(pitch) + z * cos(pitch))
            }
            val centre = V3(where.centerX, (where.bottom + where.top) / 2, where.centerZ)
            val unit = min(size.width, size.height) * 0.55 / (where.height * 1.6)
            project = { m ->
                val r = rotate(m - centre)
                Offset((size.width / 2 + r.x * unit).toFloat(), (size.height / 2 - r.y * unit).toFloat()) to -r.z
            }
            if (mesh != null && opening < 0.95f) drawMesh(mesh, project)
        }
        val frame = pose.unfolding.scene(open)
        fun screen(p: V3): Pair<Offset, Double> {
            val (a, depth) = project(pose.toModel(p))
            val b = faceOn(p)
            return Offset(a.x + (b.x - a.x) * ease.toFloat(), a.y + (b.y - a.y) * ease.toFloat()) to depth
        }
        val panels = frame.panels.map { panel -> panel to panel.points.map(::screen) }
            .sortedByDescending { (_, points) -> points.sumOf { it.second } / points.size }
        val stroke = Stroke(1.45.dp.toPx(), join = StrokeJoin.Round)
        val alpha = if (anchor != null) 0.62f + 0.38f * ease.toFloat() else 1f
        for ((panel, points) in panels) {
            val path = Path().apply {
                moveTo(points[0].first.x, points[0].first.y)
                for (p in points.drop(1)) lineTo(p.first.x, p.first.y)
                close()
            }
            val shade = FILLS[panel.group % FILLS.size]
            drawPath(path, lerp(shade, FLAT, ease.toFloat()).copy(alpha = alpha))
            if (panel.outline) drawPath(path, BORDER, style = stroke)
            else drawPath(path, BORDER.copy(alpha = 0.35f * alpha), style = Stroke(0.6.dp.toPx())) // strips of a curved side
        }
        for (line in frame.lines) {
            val points = line.map { screen(it).first }
            for (i in 0 until points.size - 1) drawLine(BORDER, points[i], points[i + 1], 1.45.dp.toPx())
        }
    }
}

/** The reconstructed mesh, flat-shaded and depth-sorted, in one drawVertices call (Android 10 and later). */
private fun DrawScope.drawMesh(mesh: MeshModel, view: (V3) -> Pair<Offset, Double>) {
    val v = mesh.vertices
    val f = mesh.faces
    val count = v.size / 3
    fun vertex(i: Int) = V3(v[3 * i].toDouble(), v[3 * i + 1].toDouble(), v[3 * i + 2].toDouble())
    val projected = List(count) { view(vertex(it)) }
    val triangles = f.size / 3
    val order = (0 until triangles).sortedByDescending { t ->
        projected[f[3 * t]].second + projected[f[3 * t + 1]].second + projected[f[3 * t + 2]].second
    }
    val positions = FloatArray(triangles * 6)
    val colors = IntArray(triangles * 6)
    order.forEachIndexed { k, t ->
        val a = f[3 * t]
        val b = f[3 * t + 1]
        val c = f[3 * t + 2]
        val normal = (vertex(b) - vertex(a)) cross (vertex(c) - vertex(a))
        val light = if (normal.length() < 1e-12) 0.5 else abs(normal.unit().y) * 0.4 + 0.45
        val grey = (110 + 120 * light).toInt().coerceIn(0, 255)
        val color = android.graphics.Color.argb(150, grey, grey, (grey + 12).coerceAtMost(255))
        intArrayOf(a, b, c).forEachIndexed { j, i ->
            positions[6 * k + 2 * j] = projected[i].first.x
            positions[6 * k + 2 * j + 1] = projected[i].first.y
            colors[3 * k + j] = color
        }
    }
    drawIntoCanvas {
        it.nativeCanvas.drawVertices(
            android.graphics.Canvas.VertexMode.TRIANGLES, positions.size, positions, 0,
            null, 0, colors, 0, null, 0, 0, android.graphics.Paint(),
        )
    }
}
