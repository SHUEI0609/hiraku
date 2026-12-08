package jp.shapescan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Behaviour of the code restored from ShapeScan 2.0 (it was also compared number for number with 2.0's build). */
class GeometryTest {
    @Test
    fun dimensionsAreCheckedLikeTwoPointZero() {
        assertNull(ShapeKind.PRISM.parameters(listOf(1.0, 1.0, 2.5, 1.0))) // not a triangle
        assertNull(ShapeKind.BOX.parameters(listOf(1.0, -1.0, 1.0)))
        assertNull(ShapeKind.CYLINDER.parameters(listOf(1.0)))
        assertEquals(ShapeParameters.Frustum(0.3, 0.5, 1.0), ShapeKind.FRUSTUM.parameters(listOf(0.3, 0.5, 1.0)))
    }

    @Test
    fun nearlyEqualFrustumBecomesACylinder() {
        val solid = SolidGeometry.build(ShapeParameters.Frustum(0.5, 0.5, 1.0))
        assertTrue(solid.parameters is ShapeParameters.Cylinder)
        assertEquals(listOf("まわり", "うえ", "した"), solid.net.faces.map { it.label })
    }

    @Test
    fun netsHaveTheirFaces() {
        assertEquals(listOf("まえ", "みぎ", "うしろ", "ひだり", "うえ", "した"), SolidGeometry.build(ShapeParameters.Box(2.0, 1.5, 1.0)).net.faces.map { it.label })
        assertEquals(listOf("よこ あ", "よこ い", "よこ う", "さんかく 1", "さんかく 2"), SolidGeometry.build(ShapeParameters.Prism(1.5, 1.5, 1.5, 2.0)).net.faces.map { it.label })
        assertEquals(listOf("まわり", "うえ", "した"), SolidGeometry.build(ShapeParameters.Frustum(1.0, 0.65, 2.0)).net.faces.map { it.label })
    }

    @Test
    fun openBoxIsItsNetAndClosedBoxIsABox() {
        val solid = SolidGeometry.build(ShapeParameters.Box(2.0, 1.5, 1.0))
        val unfolding = Unfolding(solid)
        val polygons = solid.net.faces.filterIsInstance<Polygon>()
        unfolding.frame(1.0).zip(polygons).forEach { (panel, polygon) ->
            panel.points.zip(polygon.corners).forEach { (p, c) ->
                assertEquals(c.x, p.x, 1e-12)
                assertEquals(c.y, p.y, 1e-12)
                assertEquals(0.0, p.z, 1e-12)
            }
        }
        val corners = unfolding.frame(0.0).flatMap { it.points }
        val distinct = corners.fold(listOf<V3>()) { acc, p -> if (acc.any { (it - p).length() < 1e-9 }) acc else acc + p }
        assertEquals(8, distinct.size)
    }
}
