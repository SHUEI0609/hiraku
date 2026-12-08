package jp.shapescan

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Restored from ShapeScan 2.0 (ひらく): solids, their meshes and their nets. Pure Kotlin, unit-tested on the JVM.

data class V2(val x: Double, val y: Double)

data class V3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(other: V3) = V3(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: V3) = V3(x - other.x, y - other.y, z - other.z)
    operator fun times(scale: Double) = V3(x * scale, y * scale, z * scale)
    infix fun dot(other: V3) = x * other.x + y * other.y + z * other.z
    infix fun cross(other: V3) = V3(y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x)
    fun length() = sqrt(x * x + y * y + z * z)
    fun unit() = this * (1.0 / length())
}

data class Triangle(val a: V3, val b: V3, val c: V3) {
    fun normal(): V3 {
        val n = (b - a) cross (c - a)
        return n * (1.0 / n.length())
    }
}

data class Mesh(val triangles: List<Triangle>) {
    val vertices: List<V3> = triangles.flatMap { listOf(it.a, it.b, it.c) }
}

data class Segment(val a: V2, val b: V2)

data class Bounds(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val width get() = right - left
    val height get() = bottom - top

    fun union(b: Bounds) = Bounds(min(left, b.left), min(top, b.top), max(right, b.right), max(bottom, b.bottom))

    companion object {
        fun of(points: List<V2>) = Bounds(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
    }
}

/** One piece of a net, in net coordinates (x right, y down). */
sealed interface NetFace {
    val label: String
    val bounds: Bounds
    val labelAt: V2
}

data class Polygon(override val label: String, val corners: List<V2>) : NetFace {
    override val bounds = Bounds.of(corners)
    override val labelAt = V2(corners.map { it.x }.average(), corners.map { it.y }.average())
    val edges = corners.mapIndexed { i, p -> Segment(p, corners[(i + 1) % corners.size]) }
}

/** Annular sector with its apex at (-outer, 0), opening symmetrically about +x. */
data class Sector(override val label: String, val inner: Double, val outer: Double, val angle: Double) : NetFace {
    val start get() = -angle / 2

    fun point(radius: Double, radians: Double) = V2(cos(radians) * radius - outer, sin(radians) * radius)

    override val bounds = Bounds.of(
        listOf(start, -PI / 2, 0.0, PI / 2, -start).filter { abs(it) <= angle / 2 }
            .flatMap { listOf(point(outer, it), point(inner, it)) },
    )
    override val labelAt = point((inner + outer) / 2, 0.0)
}

data class CircleFace(override val label: String, val center: V2, val radius: Double) : NetFace {
    override val bounds = Bounds(center.x - radius, center.y - radius, center.x + radius, center.y + radius)
    override val labelAt = center
}

data class Net(val faces: List<NetFace>, val folds: List<Segment> = emptyList()) {
    val bounds: Bounds = faces.map { it.bounds }.reduce { a, b -> a.union(b) }
}

enum class ShapeKind(val title: String, val dimensions: List<String>, val initial: List<Double>) {
    BOX("ちょくほうたい", listOf("よこ", "たかさ", "おくゆき"), listOf(2.0, 1.5, 1.0)),
    CYLINDER("えんちゅう", listOf("まるの おおきさ", "たかさ"), listOf(0.75, 2.0)),
    CONE("えんすい", listOf("したの まるの おおきさ", "たかさ"), listOf(1.0, 2.0)),
    FRUSTUM("えんすいだい", listOf("うえの まるの おおきさ", "したの まるの おおきさ", "たかさ"), listOf(1.0, 0.65, 2.0)),
    PRISM("さんかくちゅう", listOf("さんかくの へん あ", "さんかくの へん い", "さんかくの へん う", "ながさ"), listOf(1.5, 1.5, 1.5, 2.0));

    /** The solid with these dimensions (in [dimensions] order), or null if they don't make one. */
    fun parameters(values: List<Double>): ShapeParameters? {
        if (values.size != dimensions.size) return null
        val shape = when (this) {
            BOX -> ShapeParameters.Box(values[0], values[1], values[2])
            CYLINDER -> ShapeParameters.Cylinder(values[0], values[1])
            CONE -> ShapeParameters.Cone(values[0], values[1])
            FRUSTUM -> ShapeParameters.Frustum(values[0], values[1], values[2])
            PRISM -> ShapeParameters.Prism(values[0], values[1], values[2], values[3])
        }
        return shape.takeIf { it.valid() }
    }
}

sealed interface ShapeParameters {
    val kind: ShapeKind
    val values: List<Double>

    fun valid(): Boolean {
        if (!values.all { it.isFinite() && it in 1e-6..1e4 }) return false
        return this !is Prism || (a + b > c && a + c > b && b + c > a)
    }

    data class Box(val width: Double, val height: Double, val depth: Double) : ShapeParameters {
        override val kind get() = ShapeKind.BOX
        override val values get() = listOf(width, height, depth)
    }

    data class Cylinder(val radius: Double, val height: Double) : ShapeParameters {
        override val kind get() = ShapeKind.CYLINDER
        override val values get() = listOf(radius, height)
    }

    data class Cone(val radius: Double, val height: Double, val pointAtTop: Boolean = true) : ShapeParameters {
        override val kind get() = ShapeKind.CONE
        override val values get() = listOf(radius, height)
    }

    data class Frustum(val topRadius: Double, val bottomRadius: Double, val height: Double) : ShapeParameters {
        override val kind get() = ShapeKind.FRUSTUM
        override val values get() = listOf(topRadius, bottomRadius, height)
    }

    /** Triangular cross-section with sides a, b, c; [length] along the prism. */
    data class Prism(val a: Double, val b: Double, val c: Double, val length: Double) : ShapeParameters {
        override val kind get() = ShapeKind.PRISM
        override val values get() = listOf(a, b, c, length)
    }
}

data class Solid(val parameters: ShapeParameters, val mesh: Mesh, val net: Net)

object SolidGeometry {
    fun build(input: ShapeParameters): Solid {
        require(input.valid())
        val parameters = effectiveShape(input)
        val mesh = when (parameters) {
            is ShapeParameters.Box -> boxMesh(parameters)
            is ShapeParameters.Prism -> prismMesh(parameters)
            is ShapeParameters.Cylinder -> roundMesh(parameters.radius, parameters.radius, parameters.height)
            is ShapeParameters.Cone ->
                if (parameters.pointAtTop) roundMesh(0.0, parameters.radius, parameters.height)
                else roundMesh(parameters.radius, 0.0, parameters.height)
            is ShapeParameters.Frustum -> roundMesh(parameters.topRadius, parameters.bottomRadius, parameters.height)
        }
        val net = when (parameters) {
            is ShapeParameters.Box -> boxNet(parameters)
            is ShapeParameters.Prism -> prismNet(parameters)
            is ShapeParameters.Cylinder -> cylinderNet(parameters)
            is ShapeParameters.Cone -> coneNet(parameters)
            is ShapeParameters.Frustum -> frustumNet(parameters)
        }
        return Solid(parameters, mesh, net)
    }

    /** A frustum whose radii (nearly) match is a cylinder; one with a vanishing end is a cone. */
    private fun effectiveShape(p: ShapeParameters): ShapeParameters {
        if (p !is ShapeParameters.Frustum) return p
        val larger = max(p.topRadius, p.bottomRadius)
        val smaller = min(p.topRadius, p.bottomRadius)
        if (larger - smaller <= larger * 1e-4) return ShapeParameters.Cylinder((larger + smaller) / 2, p.height)
        if (smaller <= 1e-4 * larger) return ShapeParameters.Cone(larger, p.height, p.topRadius < p.bottomRadius)
        return p
    }

    private fun boxMesh(p: ShapeParameters.Box): Mesh {
        val x = p.width / 2
        val y = p.height / 2
        val z = p.depth / 2
        val a = V3(-x, -y, z)
        val b = V3(x, -y, z)
        val c = V3(x, y, z)
        val d = V3(-x, y, z)
        val e = V3(-x, -y, -z)
        val f = V3(x, -y, -z)
        val g = V3(x, y, -z)
        val h = V3(-x, y, -z)
        return Mesh(buildList {
            quad(a, b, c, d)
            quad(b, f, g, c)
            quad(f, e, h, g)
            quad(e, a, d, h)
            quad(d, c, g, h)
            quad(e, f, b, a)
        })
    }

    private fun MutableList<Triangle>.quad(a: V3, b: V3, c: V3, d: V3) {
        add(Triangle(a, b, c))
        add(Triangle(a, c, d))
    }

    /** Third corner of the cross-section, with side a from (0, 0) to (a, 0), b from (a, 0), c back to (0, 0). */
    fun apex(p: ShapeParameters.Prism): V2 {
        val x = ((p.c - p.b) * (p.c + p.b) + p.a * p.a) / (p.a * 2)
        val (u, v, w) = listOf(p.a, p.b, p.c).sortedDescending()
        val area4 = sqrt((v + w + u) * (w - (u - v)) * ((u - v) + w) * ((v - w) + u)) // Heron, stable form
        return V2(x, area4 / (2 * p.a))
    }

    private fun prismMesh(p: ShapeParameters.Prism): Mesh {
        val tip = apex(p)
        val cx = (p.a + tip.x) / 3
        val cy = tip.y / 3
        val z = p.length / 2
        val a = V3(-cx, -cy, z)
        val b = V3(p.a - cx, -cy, z)
        val c = V3(tip.x - cx, tip.y - cy, z)
        val d = V3(a.x, a.y, -z)
        val e = V3(b.x, b.y, -z)
        val f = V3(c.x, c.y, -z)
        return Mesh(buildList {
            add(Triangle(a, b, c))
            add(Triangle(d, f, e))
            quad(a, d, e, b)
            quad(b, e, f, c)
            quad(c, f, d, a)
        })
    }

    private fun roundMesh(top: Double, bottom: Double, height: Double): Mesh {
        val count = 96
        fun ring(radius: Double, y: Double) = List(count) {
            val a = it * 2 * PI / count
            V3(radius * cos(a), y, radius * sin(a))
        }
        val high = V3(0.0, height / 2, 0.0)
        val low = V3(0.0, -height / 2, 0.0)
        val above = ring(top, high.y)
        val below = ring(bottom, low.y)
        return Mesh(buildList {
            for (i in 0 until count) {
                val j = (i + 1) % count
                if (top > 0) {
                    add(Triangle(high, above[j], above[i]))
                    add(Triangle(below[i], above[i], above[j]))
                }
                if (bottom > 0) {
                    add(Triangle(low, below[i], below[j]))
                    add(Triangle(below[i], above[j], below[j]))
                }
            }
        })
    }

    private fun rect(label: String, x: Double, y: Double, w: Double, h: Double) =
        Polygon(label, listOf(V2(x, y), V2(x + w, y), V2(x + w, y + h), V2(x, y + h)))

    private fun boxNet(p: ShapeParameters.Box): Net {
        val w = p.width
        val h = p.height
        val d = p.depth
        val rear = w + d
        val last = rear + w
        val faces = listOf(
            rect("まえ", 0.0, 0.0, w, h), rect("みぎ", w, 0.0, d, h), rect("うしろ", rear, 0.0, w, h),
            rect("ひだり", last, 0.0, d, h), rect("うえ", w, -w, d, w), rect("した", w, h, d, w),
        )
        val folds = listOf(w, rear, last).map { Segment(V2(it, 0.0), V2(it, h)) } +
            listOf(Segment(V2(w, 0.0), V2(rear, 0.0)), Segment(V2(w, h), V2(rear, h)))
        return Net(faces, folds)
    }

    private fun prismNet(p: ShapeParameters.Prism): Net {
        val a = p.a
        val b = p.b
        val c = p.c
        val length = p.length
        val tip = apex(p)
        return Net(
            listOf(
                rect("よこ あ", 0.0, 0.0, a, length), rect("よこ い", a, 0.0, b, length), rect("よこ う", a + b, 0.0, c, length),
                Polygon("さんかく 1", listOf(V2(0.0, 0.0), V2(a, 0.0), V2(tip.x, -tip.y))),
                Polygon("さんかく 2", listOf(V2(0.0, length), V2(a, length), V2(tip.x, tip.y + length))),
            ),
            listOf(
                Segment(V2(a, 0.0), V2(a, length)), Segment(V2(a + b, 0.0), V2(a + b, length)),
                Segment(V2(0.0, 0.0), V2(a, 0.0)), Segment(V2(0.0, length), V2(a, length)),
            ),
        )
    }

    private fun cylinderNet(p: ShapeParameters.Cylinder): Net {
        val r = p.radius
        val h = p.height
        val halfWidth = r * PI
        return Net(listOf(rect("まわり", 0.0, 0.0, 2 * halfWidth, h), CircleFace("うえ", V2(halfWidth, -r), r), CircleFace("した", V2(halfWidth, h + r), r)))
    }

    private fun coneNet(p: ShapeParameters.Cone): Net {
        val s = hypot(p.height, p.radius)
        return Net(listOf(Sector("まわり", 0.0, s, p.radius * 2 * PI / s), CircleFace(if (p.pointAtTop) "した" else "うえ", V2(p.radius, 0.0), p.radius)))
    }

    private fun frustumNet(p: ShapeParameters.Frustum): Net {
        val larger = max(p.topRadius, p.bottomRadius)
        val smaller = min(p.topRadius, p.bottomRadius)
        val delta = larger - smaller
        val slant = hypot(p.height, delta)
        val sector = Sector("まわり", slant * smaller / delta, slant * larger / delta, 2 * PI * delta / slant)
        val outer = if (p.topRadius > p.bottomRadius) "うえ" else "した"
        val inner = if (p.topRadius > p.bottomRadius) "した" else "うえ"
        return Net(listOf(
            sector, CircleFace(outer, V2(larger, 0.0), larger),
            CircleFace(inner, V2(sector.bounds.left - smaller - 0.15 * larger, 0.0), smaller),
        ))
    }
}
