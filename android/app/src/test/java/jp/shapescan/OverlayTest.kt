package jp.shapescan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class OverlayTest {
    private val camera = CameraView(0.9, 0.35, 0.8, 0.78, 0.4, 0.55)
    private val m2w = ModelToWorld(V3(0.02, -0.01, 0.03), 0.6)
    private val toward = m2w.model(camera.position())
    private val centre = V2(0.1, -0.05)

    @Test
    fun projectionMatchesTheMacServer() {
        // reconstruction.View(0.7, mask).project(0.35, 0.1, -0.2, 0.15, 0.7, 0.8) with focal 0.78, plus offset (0.4, 0.55)
        val p = CameraView(0.7, 0.35, 0.8, 0.78, 0.4, 0.55).project(V3(0.1, -0.2, 0.15))
        assertEquals(0.5062129494469375, p.x, 1e-9)
        assertEquals(0.6758503030221515, p.y, 1e-9)
    }

    private fun placement(yaw: Double = 0.0, corners: List<V2> = emptyList()) = Placement(centre.x, centre.y, -0.45, 0.5, yaw, corners)

    private fun closed(pose: Pose) = pose.unfolding.scene(0.0).panels.flatMap { it.points }.map(pose.toModel)

    private fun radial(p: V3) = hypot(p.x - centre.x, p.z - centre.y)

    private fun checkHeights(points: List<V3>) {
        assertEquals(-0.45, points.minOf { it.y }, 1e-9)
        assertEquals(0.5, points.maxOf { it.y }, 1e-9)
    }

    @Test
    fun closedCylinderConeAndFrustumSitOnThePlacement() {
        val h = 0.95
        val cylinder = Overlay.pose(ShapeParameters.Cylinder(0.3, 1.0), placement(), toward)
        closed(cylinder).also(::checkHeights).forEach { assertTrue(radial(it) <= 0.3 * h + 1e-9) }
        cylinder.unfolding.scene(0.0).lines[0].map(cylinder.toModel).forEach { assertEquals(0.3 * h, radial(it), 1e-9) }

        val cone = Overlay.pose(ShapeParameters.Cone(0.4, 1.0), placement(), toward)
        closed(cone).also(::checkHeights)
        cone.unfolding.scene(0.0).lines[0].map(cone.toModel).forEach { // the base rim
            assertEquals(-0.45, it.y, 1e-9)
            assertEquals(0.4 * h, radial(it), 1e-9)
        }
        cone.unfolding.scene(0.0).lines[1].map(cone.toModel).forEach { assertEquals(0.5, it.y, 1e-9) } // apex on top

        for ((top, bottom) in listOf(0.2 to 0.35, 0.36 to 0.24)) {
            val frustum = Overlay.pose(ShapeParameters.Frustum(top, bottom, 1.0), placement(), toward)
            closed(frustum).also(::checkHeights)
            val rims = frustum.unfolding.scene(0.0).lines.take(2).map { line -> line.map(frustum.toModel) }
            rims.flatten().forEach { p ->
                val expected = if (abs(p.y + 0.45) < 1e-9) bottom * h else top * h
                assertEquals(expected, radial(p), 1e-9)
            }
        }
    }

    @Test
    fun closedBoxMatchesWidthDepthAndYaw() {
        val yaw = 0.4
        val pose = Overlay.pose(ShapeParameters.Box(0.8, 1.0, 0.5), placement(yaw), toward)
        val points = closed(pose).also(::checkHeights)
        val ex = V3(cos(yaw), 0.0, sin(yaw))
        val ez = V3(-sin(yaw), 0.0, cos(yaw))
        val c = V3(centre.x, 0.0, centre.y)
        assertEquals(0.4 * 0.95, points.maxOf { abs((it - c) dot ex) }, 1e-9)
        assertEquals(0.25 * 0.95, points.maxOf { abs((it - c) dot ez) }, 1e-9)
    }

    @Test
    fun closedPrismLandsOnTheMacCorners() {
        val corners = listOf(V2(-0.3, -0.25), V2(0.4, -0.2), V2(0.05, 0.4)).map { V2(it.x + centre.x, it.y + centre.y) }
        val d = (0..2).map { hypot(corners[(it + 1) % 3].x - corners[it].x, corners[(it + 1) % 3].y - corners[it].y) / 0.95 }
        for (view in listOf(toward, V3(-2.0, 0.3, 0.1), V3(0.0, 0.3, -2.0))) {
            val pose = Overlay.pose(ShapeParameters.Prism(d[0], d[1], d[2], 1.0), placement(corners = corners), view)
            val floor = closed(pose).also(::checkHeights).filter { abs(it.y + 0.45) < 1e-9 }
            corners.forEach { c -> assertEquals(0.0, floor.minOf { hypot(it.x - c.x, it.z - c.y) }, 1e-9) }
        }
    }

    private val shapes = listOf(
        ShapeParameters.Box(0.8, 1.0, 0.5), ShapeParameters.Cylinder(0.3, 1.0), ShapeParameters.Cone(0.4, 1.0),
        ShapeParameters.Frustum(0.36, 0.24, 1.0), ShapeParameters.Prism(0.8, 0.8, 0.8, 1.0),
    )

    @Test
    fun openNetIsFlatAndFacesTheCamera() {
        for (shape in shapes) {
            val pose = Overlay.pose(shape, placement(0.4), toward)
            val open = pose.unfolding.scene(1.0).panels.flatMap { it.points }.map(pose.toModel)
            val a = open.first()
            val b = open.maxBy { (it - a).length() }
            val c = open.maxBy { (((b - a) cross (it - a))).length() }
            val n = ((b - a) cross (c - a)).unit()
            open.forEach { assertEquals(shape.toString(), 0.0, (it - a) dot n, 1e-9) }
            val solidSide = closed(pose).let { pts -> pts.reduce(V3::plus) * (1.0 / pts.size) }
            assertTrue(shape.toString(), ((toward - a) dot n) * ((solidSide - a) dot n) < 0) // viewer and solid on opposite sides
        }
    }

    @Test
    fun faceOnLayoutKeepsTheNetAndIsNotMirrored() {
        for (shape in shapes) {
            val pose = Overlay.pose(shape, placement(0.4), toward)
            val raw = pose.unfolding.scene(1.0).panels.flatMap { it.points }
            val flat = raw.map(pose.flat)
            for (i in raw.indices step 7) for (j in raw.indices step 11) {
                assertEquals(shape.toString(), (raw[i] - raw[j]).length(), hypot(flat[i].x - flat[j].x, flat[i].y - flat[j].y), 1e-9)
            }
            // Left-right order on the face-on layout matches what the camera sees of the open net.
            val seen = raw.map { camera.project(m2w.world(pose.toModel(it))) }
            val left = flat.indices.minBy { flat[it].x }
            val right = flat.indices.maxBy { flat[it].x }
            assertTrue(shape.toString(), seen[left].x < seen[right].x)
        }
    }
}
