package jp.shapescan

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

// Placing the unfolding solid on a photo: the Mac's camera model, and the move from Unfolding's frame onto the object.

/** Image point in image heights from the photo's top-left corner, and distance along the view axis. */
data class ScreenPoint(val x: Double, val y: Double, val depth: Double)

/**
 * One photo's camera, exactly as the Mac's reconstruction.View.project: a pinhole aimed at the world origin
 * from [azimuth], [elevation] above the horizon, 1/[scale] away; the origin appears at [offsetX], [offsetY].
 */
data class CameraView(
    val azimuth: Double,
    val elevation: Double,
    val scale: Double,
    val focal: Double,
    val offsetX: Double,
    val offsetY: Double,
) {
    fun project(world: V3): ScreenPoint {
        val a = world.x * cos(azimuth) + world.z * sin(azimuth)
        val t = world.x * sin(azimuth) - world.z * cos(azimuth)
        val depth = 1 / scale + t * cos(elevation) - world.y * sin(elevation)
        val k = focal / max(depth, NEAR)
        return ScreenPoint(offsetX + k * a, offsetY - k * (world.y * cos(elevation) + t * sin(elevation)), depth)
    }

    fun position() = V3(-sin(azimuth) * cos(elevation), sin(elevation), cos(azimuth) * cos(elevation)) * (1 / scale)

    companion object {
        const val NEAR = 0.05
    }
}

/** world = center + scale * model; model coordinates are the reconstructed mesh's (height 1, centred). */
data class ModelToWorld(val center: V3, val scale: Double) {
    fun world(model: V3) = center + model * scale
    fun model(world: V3) = (world - center) * (1 / scale)
}

/** Where the Mac put a solid, in model coordinates. [corners]: a prism's cross-section, counter-clockwise in (x, z). */
data class Placement(
    val centerX: Double,
    val centerZ: Double,
    val bottom: Double,
    val top: Double,
    val yaw: Double = 0.0,
    val corners: List<V2> = emptyList(),
) {
    val height get() = top - bottom

    companion object {
        /** Standing on the origin's floor, for a solid with nothing to sit on. */
        fun standing(height: Double) = Placement(0.0, 0.0, -height / 2, height / 2)
    }
}

/**
 * An Unfolding whose closed solid sits on the object. [toModel] maps Unfolding's frame to model coordinates;
 * [flat] maps it to the face-on net layout (x right, y down, unscaled) that the view eases into as it opens.
 */
class Pose(val unfolding: Unfolding, val toModel: (V3) -> V3, val flat: (V3) -> V2)

object Overlay {
    private val UP = V3(0.0, 1.0, 0.0)

    private fun height(shape: ShapeParameters) = when (shape) {
        is ShapeParameters.Box -> shape.height
        is ShapeParameters.Cylinder -> shape.height
        is ShapeParameters.Cone -> shape.height
        is ShapeParameters.Frustum -> shape.height
        is ShapeParameters.Prism -> shape.length
    }

    private fun horizontal(v: V3) = V3(v.x, 0.0, v.z).let { if (it.length() < 1e-9) V3(0.0, 0.0, 1.0) else it.unit() }

    /**
     * [shape] placed by [placement] and opening toward [toward] (model coordinates, usually the camera): the face
     * nearest the viewer stays put, so the net ends flat facing it.
     */
    fun pose(shape: ShapeParameters, placement: Placement, toward: V3): Pose {
        val k = placement.height / height(shape)
        val base = V3(placement.centerX, placement.bottom, placement.centerZ)
        val viewer = horizontal(toward - base)
        return when (shape) {
            is ShapeParameters.Box -> {
                val ex = V3(cos(placement.yaw), 0.0, sin(placement.yaw))
                val ez = V3(-sin(placement.yaw), 0.0, cos(placement.yaw))
                // Faces with normal +-ex are as wide as the depth; +-ez as the width.
                val (normal, along) = listOf(ex to false, ex * -1.0 to false, ez to true, ez * -1.0 to true).maxBy { it.first dot viewer }
                val oriented = if (along) shape else ShapeParameters.Box(shape.depth, shape.height, shape.width)
                place(oriented, base, normal, k)
            }
            is ShapeParameters.Prism -> prism(shape, placement, base, viewer, k)
            else -> place(shape, base, viewer, k)
        }
    }

    /** The side facing the viewer becomes side a; of the two windings, the one that lands on the Mac's corners. */
    private fun prism(shape: ShapeParameters.Prism, placement: Placement, base: V3, viewer: V3, k: Double): Pose {
        val c = placement.corners
        if (c.size != 3) return place(shape, base, viewer, k)
        val centroid = V3(c.sumOf { it.x } / 3, base.y, c.sumOf { it.y } / 3) // the prism's axis
        val sides = listOf(shape.a, shape.b, shape.c)
        val outward = (0..2).map { i -> V3(c[(i + 1) % 3].y - c[i].y, 0.0, -(c[(i + 1) % 3].x - c[i].x)).let(::horizontal) }
        val front = (0..2).maxBy { outward[it] dot viewer }
        val target = (0..2).map { c[(front + it) % 3] }
        val candidates = listOf(
            ShapeParameters.Prism(sides[front], sides[(front + 1) % 3], sides[(front + 2) % 3], shape.length),
            ShapeParameters.Prism(sides[front], sides[(front + 2) % 3], sides[(front + 1) % 3], shape.length),
        )
        return candidates.map { place(it, centroid, outward[front], k) }.minBy { pose ->
            val floor = pose.unfolding.scene(0.0).panels.flatMap { it.points }.map(pose.toModel)
                .filter { abs(it.y - placement.bottom) < 1e-6 * max(1.0, k) + 1e-9 }
            target.sumOf { t -> floor.minOfOrNull { hypot(it.x - t.x, it.z - t.y) } ?: Double.MAX_VALUE }
        }
    }

    private fun place(shape: ShapeParameters, base: V3, front: V3, k: Double): Pose {
        val unfolding = Unfolding(SolidGeometry.build(shape))
        val closed = unfolding.scene(0.0)
        val points = closed.panels.flatMap { it.points }
        val effective = unfolding.solid.parameters
        val up: V3
        val axis: V3
        val hinge: V3 // a point of the face that stays put
        when (effective) {
            is ShapeParameters.Cone, is ShapeParameters.Frustum -> {
                fun centre(line: List<V3>) = line.dropLast(1).reduce(V3::plus) * (1.0 / (line.size - 1))
                val outer = centre(closed.lines[0])
                val inner = centre(closed.lines[1])
                val baseIsOuter = when (effective) {
                    is ShapeParameters.Cone -> effective.pointAtTop
                    is ShapeParameters.Frustum -> effective.bottomRadius >= effective.topRadius
                    else -> true
                }
                up = (if (baseIsOuter) inner - outer else outer - inner).unit()
                axis = outer
                hinge = closed.lines[0][closed.lines[0].size / 2]
            }
            is ShapeParameters.Cylinder -> {
                up = V3(0.0, -1.0, 0.0) // the net's y runs down the side
                axis = points.reduce(V3::plus) * (1.0 / points.size)
                hinge = closed.lines[0][closed.lines[0].size / 2]
            }
            else -> {
                up = V3(0.0, -1.0, 0.0)
                axis = points.reduce(V3::plus) * (1.0 / points.size)
                hinge = closed.panels[0].points.reduce(V3::plus) * (1.0 / closed.panels[0].points.size)
            }
        }
        val floor = axis + up * points.minOf { (it - axis) dot up }
        val out = if (effective is ShapeParameters.Box || effective is ShapeParameters.Prism) {
            // The fixed face's normal: toward its midpoint is off-normal on a scalene triangle.
            val face = closed.panels[0].points
            ((face[1] - face[0]) cross (face[2] - face[0])).unit().let { n -> if ((hinge - axis) dot n < 0) n * -1.0 else n }
        } else {
            (hinge - axis).let { it - up * (it dot up) }.unit()
        }
        val side = out cross up
        val frontM = horizontal(front)
        val sideM = frontM cross UP
        val toModel = { p: V3 ->
            val v = (p - floor) * k
            base + frontM * (v dot out) + UP * (v dot up) + sideM * (v dot side)
        }
        // Face-on layout of the flat net: screen up along the solid's up, seen from the viewer's side.
        val up2 = V2(up.x, up.y).let { val n = hypot(it.x, it.y); V2(it.x / n, it.y / n) }
        val mirror = if (out.z > 0) -1.0 else 1.0
        val right2 = V2(-up2.y * mirror, up2.x * mirror)
        val flat = { p: V3 -> V2(p.x * right2.x + p.y * right2.y, -(p.x * up2.x + p.y * up2.y)) }
        return Pose(unfolding, toModel, flat)
    }
}
