package io.github.fermin214.moerise.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.hypot
import kotlin.math.min

const val BoughAlgorithm = "bough-v1"

@Serializable
data class BoughBounds(
    @SerialName("min_x") val minX: Double, @SerialName("max_x") val maxX: Double,
    @SerialName("min_y") val minY: Double, @SerialName("max_y") val maxY: Double,
)

@Serializable
data class BoughChainPoint(val x: Double, val y: Double, val angle: Double, val t: Double, val joint: Boolean = false)

@Serializable
data class BoughBranch(
    val id: String, val depth: Int, @SerialName("group_id") val groupId: String, val year: Int,
    val w0: Double, val w1: Double, @SerialName("birth_start") val birthStart: Double,
    @SerialName("birth_end") val birthEnd: Double, val seed: Long, val points: List<BoughChainPoint>,
    val skeleton: Boolean = false, @SerialName("fade_root") val fadeRoot: Boolean = false,
)

@Serializable
data class BoughMoss(val x: Double, val y: Double, val rx: Double, val ry: Double, val rot: Double, val year: Int, val birth: Double)

@Serializable
data class BoughLabel(val id: String, val label: String, val count: Int, val x: Double, val y: Double, val birth: Double)

@Serializable
data class BoughPoint(
    val name: String, @SerialName("source_hash") val sourceHash: String, val x: Double, val y: Double,
    @SerialName("out_angle") val outAngle: Double, val rotation: Double, val size: Double, val kind: String,
    @SerialName("group_id") val groupId: String, val year: Int, val month: Int, val lod: Int, val sprite: Int,
    val birth: Double, @SerialName("word_count") val wordCount: Int, val tags: List<String>,
    val reason: String = "", val excerpt: String = "", @SerialName("create_time") val createTime: String = "",
)

@Serializable
data class BoughLink(val source: String, val target: String, val weight: Double)

private val layoutDigest = Regex("^[a-f0-9]{64}$")
private val memoName = Regex("^memos/[A-Za-z0-9_-]+$")

@Serializable
data class StarMap(
    val status: String, val algorithm: String, @SerialName("layout_version") val layoutVersion: String,
    @SerialName("layout_frame") val layoutFrame: String, @SerialName("projection_revision") val projectionRevision: Long,
    val years: List<Int>, val branches: List<BoughBranch>, val moss: List<BoughMoss>, val labels: List<BoughLabel>,
    val points: List<BoughPoint>, val links: List<BoughLink>, val bounds: BoughBounds? = null,
    @SerialName("generated_at") val generatedAt: String = "", val grouping: String = "",
    @SerialName("disabled_reason") val disabledReason: String = "",
) {
    val readable get() = status == "ready" || status == "empty"

    fun validate(): StarMap {
        require(algorithm == BoughAlgorithm) { "MAP_INCOMPATIBLE" }
        require((readable || status == "disabled") && projectionRevision >= 0) { "MAP_PROTOCOL" }
        require(if (readable) layoutDigest.matches(layoutVersion) && layoutDigest.matches(layoutFrame) &&
            grouping in setOf("tags", "seasons") && disabledReason.isEmpty()
        else layoutVersion.isEmpty() && layoutFrame.isEmpty() && disabledReason == "stargazing") { "MAP_PROTOCOL" }
        if (status != "ready") {
            require(bounds == null && years.isEmpty() && branches.isEmpty() && moss.isEmpty() &&
                labels.isEmpty() && points.isEmpty() && links.isEmpty()) { "MAP_PROTOCOL" }
            return this
        }
        require(bounds != null && bounds.minX.isFinite() && bounds.maxX.isFinite() && bounds.minY.isFinite() &&
            bounds.maxY.isFinite() && bounds.maxX > bounds.minX && bounds.maxY > bounds.minY &&
            years.isNotEmpty() && years.zipWithNext().all { (first, second) -> first < second } &&
            branches.isNotEmpty() && points.isNotEmpty() && labels.isNotEmpty()) { "MAP_PROTOCOL" }
        val groups = mutableSetOf<String>()
        require(labels.all { groups.add(it.id) && it.count > 0 && it.x.isFinite() && it.y.isFinite() && it.birth in 0.0..1.0 }) { "MAP_PROTOCOL" }
        require(branches.all { branch ->
            branch.depth in 0..3 && branch.seed in 0..0xffffffffL && (branch.groupId == "trunk" || branch.groupId in groups) &&
                branch.year in years && branch.w0.isFinite() && branch.w0 > 0 && branch.w1.isFinite() && branch.w1 > 0 &&
                branch.birthStart in 0.0..1.0 && branch.birthEnd in 0.0..1.0 && branch.birthEnd > branch.birthStart &&
                branch.points.size >= 2 && branch.points.all { it.x.isFinite() && it.y.isFinite() && it.angle.isFinite() && it.t in 0.0..1.0 }
        }) { "MAP_PROTOCOL" }
        require(moss.all { it.x.isFinite() && it.y.isFinite() && it.rx.isFinite() && it.ry.isFinite() &&
            it.rx > 0 && it.ry > 0 && it.rot.isFinite() && it.birth in 0.0..1.0 }) { "MAP_PROTOCOL" }
        val names = mutableMapOf<String, String>()
        for (point in points) {
            require(memoName.matches(point.name) && names.put(point.name, point.groupId) == null &&
                point.sourceHash.isNotBlank() && point.x.isFinite() && point.y.isFinite() && point.outAngle.isFinite() &&
                point.rotation.isFinite() && point.size.isFinite() && point.size > 0 && point.kind in setOf("bud", "red_bud", "blossom") &&
                point.groupId in groups && point.year in years && point.month in 1..12 && point.lod in 0..2 &&
                point.sprite >= 0 && point.birth in 0.0..1.0 && point.wordCount >= 0) { "MAP_PROTOCOL" }
        }
        val pairs = mutableSetOf<Pair<String, String>>()
        val degrees = mutableMapOf<String, Int>()
        for (link in links) {
            require(link.source in names && link.target in names && names[link.source] != names[link.target] &&
                link.weight in .60..1.0 &&
                pairs.add(if (link.source < link.target) link.source to link.target else link.target to link.source)) { "MAP_PROTOCOL" }
            for (name in listOf(link.source, link.target)) {
                val degree = (degrees[name] ?: 0) + 1
                require(degree <= 2) { "MAP_PROTOCOL" }
                degrees[name] = degree
            }
        }
        return this
    }
}

data class BoughPosition(val x: Double, val y: Double)

data class BoughView(val x: Double = 0.0, val y: Double = 0.0, val scale: Double = 1.0, val squeeze: Double = 1.0) {
    fun screen(x: Double, y: Double, width: Double, height: Double) =
        BoughPosition(width / 2 + (x - this.x) * scale * squeeze, height / 2 + (y - this.y) * scale)

    fun transform(factor: Double, beforeX: Double, beforeY: Double, panX: Double, panY: Double, fitScale: Double): BoughView {
        val next = (scale * factor).coerceIn(fitScale * .55, fitScale * 8)
        return BoughView(x + (beforeX / scale - (beforeX + panX) / next) / squeeze,
            y + beforeY / scale - (beforeY + panY) / next, next, squeeze)
    }
}

fun fitBough(bounds: BoughBounds?, width: Double, height: Double, density: Double): BoughView {
    val squeeze = if (width / density < 600 && height > width) .72 else 1.0
    if (bounds == null) return BoughView(squeeze = squeeze)
    val side = (width * .055).coerceIn(20 * density, 82 * density)
    val vertical = (height * .075).coerceIn(42 * density, 85 * density)
    val scale = min((width - side * 2) / ((bounds.maxX - bounds.minX) * squeeze),
        (height - vertical * 2) / (bounds.maxY - bounds.minY)).coerceAtLeast(.01)
    return BoughView((bounds.minX + bounds.maxX) / 2, (bounds.minY + bounds.maxY) / 2, scale, squeeze)
}

fun boughLod(scale: Double, fitScale: Double): Int = when {
    scale / fitScale >= 1.65 -> 2
    scale / fitScale >= 1.25 -> 1
    else -> 0
}

private val yearTones = doubleArrayOf(1.0, .86, .76, .68, .62)

fun boughYearAlpha(year: Int, latest: Int, focusYear: Int?, seed: Long): Double {
    if (focusYear != null) return if (year == focusYear) 1.0 else .18
    return (yearTones[(latest - year).coerceIn(0, 4)] * (.88 + (seed % 103) / 102.0 * .14)).coerceIn(.56, 1.0)
}

data class BoughAppearance(val alpha: Double, val kind: String)

fun boughAppearance(point: BoughPoint, latest: Int, focusYear: Int?, activeGroup: String?, bucket: Int): BoughAppearance? {
    if (point.year != focusYear && point.lod > bucket) return null
    val blossom = point.kind == "blossom" && (focusYear == null || focusYear == point.year)
    var alpha = boughYearAlpha(point.year, latest, focusYear, point.sprite.toLong())
    if (blossom && focusYear == null) alpha = maxOf(alpha, .90)
    if (activeGroup != null && point.groupId != activeGroup) alpha *= .16
    val kind = if (blossom) "blossom" else if (point.kind == "bud") "bud" else "red_bud"
    return BoughAppearance(alpha, kind)
}

fun visibleBoughPoints(map: StarMap, bucket: Int, focusYear: Int?, activeGroup: String?, growth: Double = 1.0): List<BoughPoint> {
    val latest = map.years.lastOrNull() ?: return emptyList()
    return map.points.filter { it.birth <= growth && (boughAppearance(it, latest, focusYear, activeGroup, bucket)?.alpha ?: 0.0) >= .25 }
}

fun pickBough(points: List<BoughPoint>, view: BoughView, width: Double, height: Double, x: Double, y: Double, density: Double): BoughPoint? {
    var result: BoughPoint? = null
    var nearest = Double.POSITIVE_INFINITY
    for (point in points) {
        val position = view.screen(point.x, point.y, width, height)
        val distance = hypot(position.x - x, position.y - y)
        if (distance < nearest && distance <= (point.size * view.scale * .8).coerceIn(9 * density, 22 * density)) {
            result = point
            nearest = distance
        }
    }
    return result
}
