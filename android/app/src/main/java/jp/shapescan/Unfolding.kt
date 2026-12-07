package jp.shapescan

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

// Restored from ShapeScan 2.0: folds a solid's net between closed (0) and flat (1).
// Frame: the net lies in z = 0 (x right, y down); the part attached to the first face never moves.

fun V2.v3() = V3(x, y, 0.0)

internal data class AxisRotation(val origin: V3, val end: V3, val angle: Double) {
    private val axis = (end - origin).let { it * (1 / it.length()) }
    private val sine = sin(angle)
    private val cosine = cos(angle)

    fun apply(p: V3): V3 {
        val v = p - origin
        return origin + v * cosine + (axis cross v) * sine + axis * ((axis dot v) * (1 - cosine))
    }
}

/** A flat piece at some opening; [group] tells faces apart (0 = side, 1.. = caps). */
data class Panel(val points: List<V3>, val outline: Boolean = true, val group: Int = 0)

/** Panels plus the rim lines of curved sides. */
data class UnfoldFrame(val panels: List<Panel>, val lines: List<List<V3>> = emptyList())

class Unfolding(val solid: Solid) {
    private data class Joint(val parent: Int, val child: Int, val edge: Segment, val radians: Double)

    private val polygons: List<Polygon> = solid.net.faces.filterIsInstance<Polygon>()
    private val joints: List<Joint> = when (val p = solid.parameters) {
        is ShapeParameters.Box -> polygonJoints { PI / 2 }
        is ShapeParameters.Prism -> polygonJoints { i ->
            when (i) {
                0 -> PI - insideAngle(p.a, p.b, p.c)
                1 -> PI - insideAngle(p.b, p.c, p.a)
                else -> PI / 2
            }
        }
        else -> emptyList()
    }
    private val rings = List(97) { it / 96.0 }
    private val circleOffsets = List(64) { val a = it * 2 * PI / 64; V2(cos(a), sin(a)) }

    fun frame(opening: Double): List<Panel> = scene(opening).panels

    fun scene(opening: Double): UnfoldFrame {
        val open = opening.coerceIn(0.0, 1.0)
        return when (val p = solid.parameters) {
            is ShapeParameters.Box, is ShapeParameters.Prism -> UnfoldFrame(polygonFrame(open))
            is ShapeParameters.Cylinder -> cylinderFrame(open, p)
            is ShapeParameters.Cone, is ShapeParameters.Frustum -> sectorFrame(open)
        }
    }

    /** Each fold joins the two faces sharing it; the child turns about it, folding toward -z or +z. */
    private fun polygonJoints(angle: (Int) -> Double): List<Joint> = solid.net.folds.mapIndexed { i, fold ->
        val owners = polygons.indices.filter { k ->
            polygons[k].edges.any { it == fold || (it.a == fold.b && it.b == fold.a) }
        }
        check(owners.size == 2)
        val (parent, child) = owners
        val toChild = polygons[child].labelAt.v3() - fold.a.v3()
        val sign = if (((fold.b.v3() - fold.a.v3()) cross toChild).z > 0) -1 else 1
        Joint(parent, child, fold, sign * angle(i))
    }

    private fun polygonFrame(open: Double): List<Panel> {
        val rotations = Array(polygons.size) { emptyList<AxisRotation>() }
        for (joint in joints) {
            val hinge = AxisRotation(joint.edge.a.v3(), joint.edge.b.v3(), joint.radians * (1 - open))
            rotations[joint.child] = listOf(hinge) + rotations[joint.parent]
        }
        return polygons.mapIndexed { i, polygon ->
            Panel(polygon.corners.map { corner -> rotations[i].fold(corner.v3()) { p, r -> r.apply(p) } }, group = i)
        }
    }

    private fun cylinderFrame(open: Double, p: ShapeParameters.Cylinder): UnfoldFrame {
        val r = p.radius
        val h = p.height
        val middle = r * PI
        val bend = 1 - open
        fun rim(y: Double) = rings.map { t ->
            val a = (t - 0.5) * 2 * PI
            if (bend < 1e-8) V3(middle + r * a, y, 0.0)
            else V3(middle + sin(bend * a) * r / bend, y, cosMinusOne(bend * a) * r / bend)
        }
        val top = rim(0.0)
        val bottom = rim(h)
        val capAngle = PI * open / 2
        val caps = listOf(-1 to 0.0, 1 to h).mapIndexed { i, (side, y) ->
            val a = V3(0.0, side * sin(capAngle), -cos(capAngle))
            disc(V3(middle, y, 0.0) + a * r, a, V3(1.0, 0.0, 0.0), r, i + 1)
        }
        return curvedFrame(top, bottom, caps)
    }

    private fun sectorFrame(open: Double): UnfoldFrame {
        val sector = solid.net.faces.filterIsInstance<Sector>().single()
        val beta = asin((sector.angle / (2 * PI)).coerceIn(0.0, 1.0))
        val openingAngle = beta + (PI / 2 - beta) * open
        val s = sin(openingAngle)
        val c = cos(openingAngle)
        val caps = solid.net.faces.filterIsInstance<CircleFace>().mapIndexed { i, circle ->
            val far = i == 1 // the smaller circle, at the sector's inner rim
            val inner = if (far) sector.inner - sector.outer else 0.0
            val from = -PI / 2 - beta
            val turn = from + ((if (far) -PI else 0.0) - from) * open
            val a = V3(cos(turn), 0.0, sin(turn))
            val slide = if (far) (circle.center.x - (inner - circle.radius)) * open * open else 0.0
            disc(V3(inner, 0.0, 0.0) + a * circle.radius + V3(slide, 0.0, 0.0), a, V3(0.0, 1.0, 0.0), circle.radius, i + 1)
        }
        fun rim(radius: Double) = rings.map { t ->
            val angle = sector.angle * (t - 0.5) / s
            val drop = radius * s * cosMinusOne(angle)
            V3(radius - sector.outer + s * drop, radius * s * sin(angle), c * drop)
        }
        return curvedFrame(rim(sector.outer), rim(sector.inner), caps)
    }

    private fun curvedFrame(top: List<V3>, bottom: List<V3>, caps: List<Panel>): UnfoldFrame {
        val bands = top.zipWithNext().mapIndexed { i, (a, b) -> Panel(listOf(a, b, bottom[i + 1], bottom[i]), outline = false) }
        return UnfoldFrame(
            bands + caps,
            listOf(top, bottom, listOf(top.first(), bottom.first()), listOf(top.last(), bottom.last())),
        )
    }

    private fun disc(center: V3, a: V3, b: V3, radius: Double, group: Int) =
        Panel(circleOffsets.map { center + a * (it.x * radius) + b * (it.y * radius) }, group = group)

    private fun insideAngle(a: Double, b: Double, opposite: Double) =
        acos(((a * a + b * b - opposite * opposite) / (2 * a * b)).coerceIn(-1.0, 1.0))

    private fun cosMinusOne(a: Double) = -2 * sin(a / 2).pow(2)
}
