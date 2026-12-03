package io.github.fermin214.moerise.presentation

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas as NativeCanvas
import android.graphics.Color as NativeColor
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.fermin214.moerise.data.epochMillis
import io.github.fermin214.moerise.domain.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.withContext
import kotlin.math.*

private const val maxBoughPixels = 2_600_000
private const val replaySteps = 36
private val budHighlight = ColorMatrixColorFilter(floatArrayOf(
    .88f, 0f, 0f, 0f, 30.6f,
    0f, .88f, 0f, 0f, 30.6f,
    0f, 0f, .88f, 0f, 30.6f,
    0f, 0f, 0f, 1f, 0f,
))

private fun flowerSize(point: BoughPoint, kind: String) = (if (kind == "red_bud") min(point.size, 10.6) else point.size) * 2.30

private fun flowerDiameter(point: BoughPoint, kind: String, growth: Double): Double {
    val bloom = if (growth >= 1) 1.0 else 1 - (1 - ((growth - point.birth) / .055).coerceIn(0.0, 1.0)).pow(3)
    return flowerSize(point, kind) * bloom
}

private fun flowerCenter(point: BoughPoint, kind: String, size: Double): Pair<Double, Double> {
    val offset = if (kind == "blossom") 0.0 else size * .08
    return point.x + cos(point.outAngle) * offset to point.y + sin(point.outAngle) * offset
}

internal fun boughRasterSize(width: Int, height: Int): IntSize {
    val ratio = min(1.0, sqrt(maxBoughPixels / (width.toDouble() * height)))
    val rasterWidth = max(1, (width * ratio).toInt())
    return IntSize(rasterWidth, max(1, min((height * ratio).toInt(), maxBoughPixels / rasterWidth)))
}

private data class InkSample(val point: BoughChainPoint, val width: Double)

private class InkBrush(private val canvas: NativeCanvas, private val assets: BoughAssets) {
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounds = RectF()
    private val palette = assets.palette

    private fun stamp(bitmap: Bitmap, x: Double, y: Double, angle: Double, width: Double, height: Double,
        alpha: Double) {
        if (width <= 0 || height <= 0) return
        bitmapPaint.alpha = (alpha.coerceIn(0.0, 1.0) * 255).roundToInt()
        canvas.save()
        canvas.translate(x.toFloat(), y.toFloat())
        canvas.rotate((angle * 180 / PI).toFloat())
        bounds.set((-width / 2).toFloat(), (-height / 2).toFloat(), (width / 2).toFloat(), (height / 2).toFloat())
        canvas.drawBitmap(bitmap, null, bounds, bitmapPaint)
        canvas.restore()
    }

    fun branch(branch: BoughBranch, growth: Double, alpha: Double) {
        val progress = ((growth - branch.birthStart) / (branch.birthEnd - branch.birthStart)).coerceIn(0.0, 1.0)
        if (progress <= .001) return
        val end = max(1, ((branch.points.size - 1) * progress).toInt())
        val samples = List(end + 1) { index ->
            val point = branch.points[index]
            val taper = if (progress < .99 && index == end) .22 else 1.0
            val joint = if (point.joint) 1.24 else 1.0
            val width = inkMix(branch.w0, branch.w1, point.t.pow(.86)) *
                (.88 + inkFlow(branch.seed * .019 + point.t * 5.2) * .28) * taper * joint
            InkSample(point, max(.45, width))
        }
        if (branch.depth <= 1) {
            oldWood(branch, samples, alpha)
            bristles(branch, samples, alpha)
        } else twig(branch, samples, alpha)
    }

    private fun oldWood(branch: BoughBranch, samples: List<InkSample>, alpha: Double) {
        val baseStep = if (branch.depth == 0) 3.2 else 2.6
        for (index in 0 until samples.lastIndex) {
            val (first, w0) = samples[index]
            val (next, w1) = samples[index + 1]
            val length = hypot(next.x - first.x, next.y - first.y)
            val steps = max(1, ceil(length / max(1.4, min(baseStep, w0 * .28))).toInt())
            val nx = -sin(first.angle)
            val ny = cos(first.angle)
            for (step in 0 until steps) {
                val fraction = step.toDouble() / steps
                val x = inkMix(first.x, next.x, fraction)
                val y = inkMix(first.y, next.y, fraction)
                val time = inkMix(first.t, next.t, fraction)
                val width = inkMix(w0, w1, fraction)
                val wet = inkFlow(branch.seed * .031 + time * 4.4)
                val fade = if (branch.fadeRoot) (1 - time).pow(1.35) else 1.0
                if (fade < .04) continue
                val seed = (branch.seed + index * 37L + step * 13L) and 0xffffffffL
                val jitter = (inkHash(seed * .71) - .5) * width * .16
                if (wet > .32 || branch.depth == 0) {
                    stamp(assets.washDabs[(seed % 3).toInt()], x + nx * jitter, y + ny * jitter,
                        first.angle + (inkHash(seed * 1.13) - .5) * .35,
                        width * (2.35 + wet * .45), width * (1.85 + wet * .35),
                        (if (branch.depth == 0) .36 else .28) * (.65 + wet * .5) * alpha * fade)
                }
                stamp(assets.inkDabs[(seed % 4).toInt()], x + nx * jitter * .6, y + ny * jitter * .6,
                    first.angle + (inkHash(seed * 2.17) - .5) * .28, width * 1.92, width * 1.48,
                    (.38 + wet * .44) * alpha * fade)
                if (!branch.fadeRoot && (wet > .46 || first.joint)) {
                    val bias = width * (.20 + (inkHash(seed * 3.1) - .5) * .14)
                    stamp(assets.deepDabs[(seed % 3).toInt()], x + nx * bias, y + ny * bias,
                        first.angle + (inkHash(seed * 1.77) - .5) * .40,
                        width * (if (first.joint) 1.55 else 1.24), width * (if (first.joint) 1.28 else .92),
                        (if (first.joint) .58 else .34 + (wet - .46) * .65) * alpha)
                }
            }
        }
    }

    private fun bristles(branch: BoughBranch, samples: List<InkSample>, alpha: Double) {
        val count = if (branch.depth == 0) 9 else 6
        paint.strokeCap = Paint.Cap.ROUND
        repeat(count) { bristle ->
            val lane = bristle.toDouble() / (count - 1) - .5
            val seed = branch.seed + bristle * 197
            val edge = abs(lane) > .32
            val color = if (lane > .12) palette.deep else palette.ink
            var previous: Pair<Float, Float>? = null
            for ((index, sample) in samples.withIndex()) {
                val (point, width) = sample
                val fade = if (branch.fadeRoot) (1 - point.t).pow(1.25) else 1.0
                val flow = inkFlow(seed * .041 + point.t * 6.8)
                val threshold = if (branch.fadeRoot) .28 + point.t * .42 else if (edge) .36 else .44
                if (flow <= threshold || fade <= .08) {
                    previous = null
                    continue
                }
                val off = lane * width * .84 + (inkNoise(seed * .07 + index * .85) - .5) * width * .14
                val x = (point.x - sin(point.angle) * off).toFloat()
                val y = (point.y + cos(point.angle) * off).toFloat()
                previous?.let { (px, py) ->
                    paint.color = inkAlpha(color, (.28 + (flow - threshold) * .92) * alpha * fade)
                    paint.strokeWidth = max(.55, width * if (edge) .16 else .13).toFloat()
                    canvas.drawLine(px, py, x, y, paint)
                }
                previous = x to y
            }
        }
    }

    private fun twig(branch: BoughBranch, samples: List<InkSample>, alpha: Double) {
        fun outline(wash: Boolean): Path {
            val path = Path()
            for (step in 0 until samples.size * 2) {
                val left = step < samples.size
                val index = if (left) step else samples.size * 2 - step - 1
                val (point, width) = samples[index]
                val wobble = (inkNoise(branch.seed * .083 + index * .92) - .5) * min(1.1, width * .45)
                val half = width * .5 * (.86 + inkNoise(branch.seed * .047 + index * 1.25) * .28)
                val stroke = if (wash) half * 1.55 + .35 else half
                val offset = wobble + if (left) stroke else -stroke
                val x = (point.x - sin(point.angle) * offset).toFloat()
                val y = (point.y + cos(point.angle) * offset).toFloat()
                if (step == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            return path
        }
        if (branch.depth == 2) {
            paint.color = inkAlpha(palette.wash, .20 * alpha)
            canvas.drawPath(outline(true), paint)
        }
        val first = samples.first().point
        val last = samples.last().point
        val base = if (branch.depth == 2) .80 else .66
        paint.color = NativeColor.BLACK
        paint.shader = LinearGradient(first.x.toFloat(), first.y.toFloat(), last.x.toFloat(), last.y.toFloat(),
            intArrayOf(inkAlpha(palette.ink, base * 1.05 * alpha), inkAlpha(palette.twig, base * .86 * alpha),
                inkAlpha(palette.twig, base * .72 * alpha)), floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawPath(outline(false), paint)
        paint.shader = null
        if (branch.depth == 2) {
            for ((index, sample) in samples.withIndex()) {
                if (!sample.point.joint || index == samples.lastIndex) continue
                stamp(assets.inkDabs[((branch.seed + index) % 4).toInt()], sample.point.x, sample.point.y,
                    0.0, sample.width * 2.2, sample.width * 2.2, .28 * alpha)
            }
        }
    }

    fun moss(mark: BoughMoss) {
        paint.color = inkAlpha(palette.moss, .62)
        canvas.save()
        canvas.translate(mark.x.toFloat(), mark.y.toFloat())
        canvas.rotate((mark.rot * 180 / PI).toFloat())
        canvas.drawOval(-mark.rx.toFloat(), -mark.ry.toFloat(), mark.rx.toFloat(), mark.ry.toFloat(), paint)
        canvas.restore()
    }

    fun flower(point: BoughPoint, appearance: BoughAppearance, growth: Double, selected: Boolean = false) {
        val blossom = appearance.kind == "blossom"
        val red = appearance.kind == "red_bud"
        val images = when {
            blossom -> assets.blossoms
            red -> assets.redBuds
            else -> assets.buds
        }
        val size = flowerDiameter(point, appearance.kind, growth)
        val (x, y) = flowerCenter(point, appearance.kind, size)
        val diameter = if (selected) size * 1.25 else size
        bitmapPaint.colorFilter = if (selected && !blossom && !red) budHighlight else null
        stamp(images[point.sprite % images.size], x, y, if (blossom) point.rotation else point.outAngle,
            diameter, diameter, if (selected) 1.0 else appearance.alpha)
    }
}

private suspend fun bakeBough(bitmap: Bitmap, map: StarMap, assets: BoughAssets, view: BoughView,
    activeGroup: String?, focusYear: Int?, bucket: Int, growth: Double) {
    val canvas = NativeCanvas(bitmap)
    val job = currentCoroutineContext()
    val brush = InkBrush(canvas, assets)
    val latest = map.years.last()
    canvas.save()
    canvas.translate(bitmap.width / 2f, bitmap.height / 2f)
    canvas.scale((view.scale * view.squeeze).toFloat(), view.scale.toFloat())
    canvas.translate(-view.x.toFloat(), -view.y.toFloat())
    val branches = map.branches.map { branch ->
        val tone = if (branch.skeleton) 1.0 else boughYearAlpha(branch.year, latest, focusYear, branch.seed)
        branch to if (activeGroup != null && branch.groupId != "trunk" && branch.groupId != activeGroup) tone * .22 else tone
    }.sortedWith(compareBy<Pair<BoughBranch, Double>> { it.second }.thenBy { it.first.depth })
    for ((branch, alpha) in branches) {
        job.ensureActive()
        brush.branch(branch, growth, alpha)
    }
    for (moss in map.moss) if (moss.birth <= growth) brush.moss(moss)
    for (blossom in listOf(false, true)) {
        for (point in map.points) {
            job.ensureActive()
            if (point.birth > growth) continue
            val appearance = boughAppearance(point, latest, focusYear, activeGroup, bucket) ?: continue
            if ((appearance.kind == "blossom") == blossom) brush.flower(point, appearance, growth)
        }
    }
    canvas.restore()
    val texture = Paint().apply {
        shader = BitmapShader(assets.tooth, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        blendMode = BlendMode.DST_OUT
    }
    canvas.drawRect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat(), texture)
}

private class BoughPaper(private val assets: BoughAssets, size: IntSize, density: Float) {
    private val paper = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(assets.paper, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).also {
            it.setLocalMatrix(Matrix().apply { setScale(density, density) })
        }
    }
    private val edges = run {
        val width = size.width.toFloat()
        val height = size.height.toFloat()
        val fade = 16 * density
        val color = inkAlpha(assets.palette.paper, 1.0)
        fun edge(x: Float, y: Float, dx: Float, dy: Float): Pair<RectF, Paint> {
            val rect = RectF(min(x, x + dx), min(y, y + dy),
                if (dx == 0f) width else max(x, x + dx), if (dy == 0f) height else max(y, y + dy))
            val tint = Paint().apply {
                shader = LinearGradient(x, y, x + dx, y + dy, intArrayOf(color, color, assets.palette.paper),
                    floatArrayOf(0f, 1f / 16, 1f), Shader.TileMode.CLAMP)
            }
            return rect to tint
        }
        listOf(edge(0f, 0f, fade, 0f), edge(width, 0f, -fade, 0f),
            edge(0f, 0f, 0f, fade), edge(0f, height, 0f, -fade))
    }
    private val ink = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        blendMode = if (assets.dark) BlendMode.SRC_OVER else BlendMode.MULTIPLY
    }
    private val overlay = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val wash = Paint(Paint.ANTI_ALIAS_FLAG)
    private val curve = Path()
    private val destination = RectF()

    fun draw(canvas: NativeCanvas, width: Float, height: Float, frame: BoughFrame?,
        view: BoughView?, selected: String?, visible: List<BoughPoint>, map: StarMap?, density: Float) {
        canvas.drawRect(0f, 0f, width, height, paper)
        for ((rect, tint) in edges) canvas.drawRect(rect, tint)
        if (frame == null || view == null) return
        val bitmap = frame.bitmap
        val bakeView = frame.sceneKey.view
        val scale = view.scale / bakeView.scale
        val center = view.screen(bakeView.x, bakeView.y, width.toDouble(), height.toDouble())
        val halfWidth = bitmap.width * scale * view.squeeze / bakeView.squeeze / 2
        val halfHeight = bitmap.height * scale / 2
        destination.set((center.x - halfWidth).toFloat(), (center.y - halfHeight).toFloat(),
            (center.x + halfWidth).toFloat(), (center.y + halfHeight).toFloat())
        val point = visible.firstOrNull { it.name == selected }
        val scene = frame.sceneKey
        val appearance = if (point != null && map != null) {
            boughAppearance(point, map.years.last(), scene.year, scene.group, scene.bucket)
        } else null
        fun world() {
            canvas.translate(width / 2, height / 2)
            canvas.scale((view.scale * view.squeeze).toFloat(), view.scale.toFloat())
            canvas.translate(-view.x.toFloat(), -view.y.toFloat())
        }
        if (point != null && appearance != null) {
            val palette = assets.palette
            val size = flowerSize(point, appearance.kind)
            val (x, y) = flowerCenter(point, appearance.kind, size)
            val radius = max(9 * density / view.scale, size * .52).toFloat()
            wash.shader = RadialGradient(x.toFloat(), y.toFloat(), radius,
                intArrayOf(inkAlpha(palette.active, palette.bloomWashAlpha),
                    inkAlpha(palette.active, .08), inkAlpha(palette.active, 0.0)),
                floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
            canvas.save()
            world()
            canvas.drawRect(x.toFloat() - radius, y.toFloat() - radius, x.toFloat() + radius, y.toFloat() + radius, wash)
            canvas.restore()
        }
        canvas.drawBitmap(bitmap, null, destination, ink)
        if (point == null || appearance == null) return
        val start = view.screen(point.x, point.y, width.toDouble(), height.toDouble())
        for (link in map?.links.orEmpty()) {
            val target = when (point.name) {
                link.source -> link.target
                link.target -> link.source
                else -> continue
            }
            val echo = visible.firstOrNull { it.name == target } ?: continue
            val end = view.screen(echo.x, echo.y, width.toDouble(), height.toDouble())
            curve.rewind()
            curve.moveTo(start.x.toFloat(), start.y.toFloat())
            curve.quadTo(((start.x + end.x) / 2).toFloat(),
                ((start.y + end.y) / 2 - min(65 * density.toDouble(), abs(start.x - end.x) * .22)).toFloat(),
                end.x.toFloat(), end.y.toFloat())
            overlay.color = assets.palette.echo
            overlay.strokeWidth = (.7 + link.weight * .4).toFloat() * density
            canvas.drawPath(curve, overlay)
        }
        canvas.save()
        world()
        InkBrush(canvas, assets).flower(point, appearance, 1.0, selected = true)
        canvas.restore()
    }
}

private data class BoughSceneKey(
    val layoutVersion: String?, val dark: Boolean, val group: String?, val year: Int?,
    val bucket: Int, val size: IntSize?, val view: BoughView,
)

private data class BoughFrame(
    val bitmap: Bitmap, val points: List<BoughPoint>, val sceneKey: BoughSceneKey, val map: StarMap, val progress: Double,
) {
    val complete get() = progress == 1.0

    fun hitsFlower(x: Double, y: Double, selected: String?): Boolean {
        val latest = map.years.last()
        return map.points.any { point ->
            if (point.birth > progress) return@any false
            val appearance = boughAppearance(point, latest, sceneKey.year, sceneKey.group, sceneKey.bucket) ?: return@any false
            val diameter = flowerDiameter(point, appearance.kind, progress)
            val (centerX, centerY) = flowerCenter(point, appearance.kind, diameter)
            val magnification = if (point.name == selected && appearance.alpha >= .25) 1.25 else 1.0
            val radius = diameter * (if (appearance.kind == "blossom") .38 else .30) * magnification
            radius > 0 && hypot(x - centerX, y - centerY) <= radius
        }
    }
}

private class BoughRaster {
    var published by mutableStateOf<BoughFrame?>(null)
        private set

    suspend fun produce(sceneKey: BoughSceneKey, map: StarMap, progress: Double, dispatcher: CoroutineDispatcher,
        canPublish: () -> Boolean, bake: suspend (Bitmap) -> List<BoughPoint>) {
        val size = requireNotNull(sceneKey.size)
        var pending: Bitmap? = null
        try {
            val frame = withContext(dispatcher) {
                val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                pending = bitmap
                BoughFrame(bitmap, bake(bitmap), sceneKey, map, progress)
            }
            currentCoroutineContext().ensureActive()
            if (!canPublish()) return
            val old = published
            published = frame
            pending = null
            old?.bitmap?.recycle()
        } finally {
            pending?.recycle()
        }
    }

    fun clear() {
        val old = published
        published = null
        old?.bitmap?.recycle()
    }
}

internal fun boughLabel(label: BoughLabel, strings: Strings) = when (label.id) {
    "misc" -> strings.text("散记", "Misc")
    "season:spring" -> strings.text("春", "Spring")
    "season:summer" -> strings.text("夏", "Summer")
    "season:autumn" -> strings.text("秋", "Autumn")
    "season:winter" -> strings.text("冬", "Winter")
    else -> label.label
}

@Composable
internal fun BoughCanvas(
    state: StarMapState, strings: Strings, dark: Boolean, growth: () -> Double, focusRequester: FocusRequester,
    onSize: (Double, Double, Double) -> Unit, onTransform: (Double, Double, Double, Double, Double) -> Unit,
    onGroup: (String) -> Unit, onPick: (String) -> Unit, onFit: () -> Unit, onRefresh: () -> Unit, onDrawn: (Long) -> Unit,
    onTouchStart: () -> Unit = {},
    bakeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val density = LocalDensity.current
    var size by remember { mutableStateOf(IntSize.Zero) }
    val map = state.snapshot
    val view = state.view
    val activeGrowth by rememberUpdatedState(growth)
    fun requestedStep() = (activeGrowth() * replaySteps).toInt().coerceIn(0, replaySteps)
    val bakeStep = requestedStep()
    val bucket = boughLod(view?.scale ?: state.fitScale, state.fitScale)
    val assets = remember(dark) { BoughAssets(dark) }
    val rasterSize = if (size.width > 0 && size.height > 0) boughRasterSize(size.width, size.height) else null
    val paper = remember(assets, size, density.density) { BoughPaper(assets, size, density.density) }
    val fit = remember(map?.layoutVersion, size, density.density) {
        fitBough(map?.bounds, size.width.toDouble(), size.height.toDouble(), density.density.toDouble())
    }
    val bakeView = remember(fit, rasterSize, size) {
        fit.copy(scale = fit.scale * (rasterSize?.height ?: 1) / max(1, size.height))
    }
    val sceneKey = BoughSceneKey(map?.layoutVersion, dark, state.activeGroup, state.focusYear, bucket, rasterSize, bakeView)
    val drawn by rememberUpdatedState(onDrawn)
    val raster = remember { BoughRaster() }
    DisposableEffect(Unit) { onDispose { raster.clear() } }
    LaunchedEffect(sceneKey) {
        if (rasterSize == null || map?.bounds == null) return@LaunchedEffect
        suspend fun render(step: Int) {
            val complete = step == replaySteps
            val progress = (step.toDouble() / replaySteps).coerceAtLeast(.02)
            val start = epochMillis()
            raster.produce(sceneKey, map, progress, bakeDispatcher,
                canPublish = { complete == (requestedStep() == replaySteps) }) {
                bakeBough(it, map, assets, bakeView, sceneKey.group, sceneKey.year, sceneKey.bucket, progress)
                if (complete) visibleBoughPoints(map, sceneKey.bucket, sceneKey.year, sceneKey.group, progress)
                else emptyList()
            }
            if (complete && requestedStep() == replaySteps) drawn((epochMillis() - start).coerceAtLeast(0))
        }
        snapshotFlow { requestedStep() == replaySteps }.collectLatest { complete ->
            if (complete) render(replaySteps)
            else snapshotFlow { requestedStep() }.filter { it < replaySteps }.conflate().collect { render(it) }
        }
    }
    val published = raster.published
    val readyFrame = published?.takeIf { it.sceneKey == sceneKey && it.complete && bakeStep == replaySteps }
    val visible = readyFrame?.points.orEmpty()
    val labelProgress = published?.takeIf { it.sceneKey.layoutVersion == sceneKey.layoutVersion }?.progress ?: 0.0
    val activeView by rememberUpdatedState(view)
    val activeFrame by rememberUpdatedState(readyFrame)
    val transform by rememberUpdatedState(onTransform)
    val selectPoint by rememberUpdatedState(onPick)
    val touchStart by rememberUpdatedState(onTouchStart)
    val reset by rememberUpdatedState(onFit)
    var focused by remember(map?.layoutFrame) { mutableStateOf<String?>(null) }
    val keyboardPoint = visible.firstOrNull { it.name == focused }
    val selected by rememberUpdatedState(state.selected ?: keyboardPoint?.name)
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged {
        size = it
        onSize(it.width.toDouble(), it.height.toDouble(), density.density.toDouble())
    }.focusRequester(focusRequester).onKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown || event.isAltPressed || event.isCtrlPressed || event.isMetaPressed) return@onKeyEvent false
        val step = (if (event.isShiftPressed) 100 else 40) * density.density.toDouble()
        when (event.key) {
            Key.Tab -> if (visible.isNotEmpty()) {
                val current = visible.indexOfFirst { it.name == focused }
                val index = if (current < 0 && event.isShiftPressed) visible.lastIndex else
                    (current + (if (event.isShiftPressed) -1 else 1) + visible.size) % visible.size
                focused = visible[index].name
                val point = visible[index]
                if (view != null) {
                    val location = view.screen(point.x, point.y, size.width.toDouble(), size.height.toDouble())
                    if (location.x !in 0.0..size.width.toDouble() || location.y !in 0.0..size.height.toDouble()) {
                        onTransform(1.0, 0.0, 0.0, size.width / 2.0 - location.x, size.height / 2.0 - location.y)
                    }
                }
                true
            } else false
            Key.Enter, Key.NumPadEnter -> keyboardPoint?.let { onPick(it.name); true } ?: false
            Key.R -> { onRefresh(); true }
            Key.Home, Key.MoveHome -> { onFit(); true }
            Key.Plus, Key.Equals -> { onTransform(1.25, 0.0, 0.0, 0.0, 0.0); true }
            Key.Minus -> { onTransform(.8, 0.0, 0.0, 0.0, 0.0); true }
            Key.DirectionLeft -> { onTransform(1.0, 0.0, 0.0, step, 0.0); true }
            Key.DirectionRight -> { onTransform(1.0, 0.0, 0.0, -step, 0.0); true }
            Key.DirectionUp -> { onTransform(1.0, 0.0, 0.0, 0.0, step); true }
            Key.DirectionDown -> { onTransform(1.0, 0.0, 0.0, 0.0, -step); true }
            else -> false
        }
    }.focusable()) {
        Canvas(Modifier.fillMaxSize().testTag("bough_canvas").semantics {
            contentDescription = keyboardPoint?.excerpt?.takeIf { it.isNotBlank() } ?: strings.text("折枝", "Bough")
        }.pointerInput(density.density, map?.layoutFrame) {
            var blankPosition = Offset.Unspecified
            var blankTime = 0L
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val base = activeView ?: return@awaitEachGesture
                val frame = activeFrame
                val painted = raster.published
                val x = down.position.x.toDouble()
                val y = down.position.y.toDouble()
                val point = painted?.let { pickBough(it.points, base, size.width.toDouble(), size.height.toDouble(), x, y, density.density.toDouble()) }
                val worldX = base.x + (x - size.width / 2.0) / (base.scale * base.squeeze)
                val worldY = base.y + (y - size.height / 2.0) / base.scale
                val flowerUnderPointer = point != null || painted?.hitsFlower(worldX, worldY, selected.takeIf { frame === painted }) == true
                touchStart()
                var moved = false
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || change.isConsumed) {
                        blankPosition = Offset.Unspecified
                        break
                    }
                    if (!change.pressed) {
                        if (!moved && painted != null) {
                            val interval = down.uptimeMillis - blankTime
                            if (flowerUnderPointer) {
                                blankPosition = Offset.Unspecified
                                if (point != null && frame === painted && activeFrame === frame && raster.published === frame) selectPoint(point.name)
                            } else if (blankPosition != Offset.Unspecified &&
                                interval in viewConfiguration.doubleTapMinTimeMillis..viewConfiguration.doubleTapTimeoutMillis &&
                                (down.position - blankPosition).getDistance() <= 24.dp.toPx()) {
                                blankPosition = Offset.Unspecified
                                reset()
                            } else {
                                blankPosition = down.position
                                blankTime = change.uptimeMillis
                            }
                        } else blankPosition = Offset.Unspecified
                        break
                    }
                    val multi = event.changes.count { it.pressed } > 1
                    val movement = change.position - down.position
                    val firstMove = !moved
                    if (multi || movement.getDistance() > viewConfiguration.touchSlop) moved = true
                    if (!moved) continue
                    val center = event.calculateCentroid(useCurrent = false)
                    val pan = if (firstMove && !multi) movement else event.calculatePan()
                    if (center.x.isFinite() && center.y.isFinite()) transform(event.calculateZoom().toDouble(),
                        center.x.toDouble() - size.width / 2.0, center.y.toDouble() - size.height / 2.0,
                        pan.x.toDouble(), pan.y.toDouble())
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                }
            }
        }) {
            drawIntoCanvas { canvas ->
                val frame = raster.published.takeIf { map?.bounds != null }
                paper.draw(canvas.nativeCanvas, this.size.width, this.size.height, frame, view,
                    state.selected ?: keyboardPoint?.name, visible, map, density.density)
            }
        }
        if (view != null) {
            for (point in visible) {
                val position = view.screen(point.x, point.y, size.width.toDouble(), size.height.toDouble())
                if (position.x !in 0.0..size.width.toDouble() || position.y !in 0.0..size.height.toDouble()) continue
                val label = point.excerpt.ifBlank { point.tags.joinToString(" ") { "#$it" }.ifBlank { strings.text("附件笔记", "Attachment note") } }
                key(point.name) {
                    Box(Modifier.offset { IntOffset(position.x.roundToInt() - 9.dp.roundToPx(), position.y.roundToInt() - 9.dp.roundToPx()) }
                        .size(18.dp).semantics {
                            contentDescription = label
                            onClick { onPick(point.name); true }
                        }.testTag("map_point_${point.name}"))
                }
            }
            for (label in map?.labels.orEmpty()) {
                if (published == null || label.birth > labelProgress) continue
                val position = view.screen(label.x, label.y, size.width.toDouble(), size.height.toDouble())
                if (position.x !in 0.0..size.width.toDouble() || position.y !in 0.0..size.height.toDouble()) continue
                BoughLabelAt(boughLabel(label, strings), position, assets.palette, label.id == state.activeGroup,
                    if (readyFrame != null) { { onGroup(label.id) } } else null)
            }
        }
    }
}

@Composable
private fun BoughLabelAt(text: String, position: BoughPosition, palette: BoughPalette, active: Boolean, tap: (() -> Unit)?) {
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    Text(text, Modifier.offset { IntOffset(position.x.roundToInt() - bounds.width / 2, position.y.roundToInt() - bounds.height / 2) }
        .onSizeChanged { bounds = it }.then(if (tap != null) Modifier.clickable(role = Role.Button, onClick = tap) else Modifier)
        .padding(horizontal = 4.dp, vertical = 3.dp),
        style = MaterialTheme.typography.bodyMedium, fontSize = 15.sp, color = Color(if (active) inkAlpha(palette.active, 1.0) else palette.label),
        maxLines = 1)
}
