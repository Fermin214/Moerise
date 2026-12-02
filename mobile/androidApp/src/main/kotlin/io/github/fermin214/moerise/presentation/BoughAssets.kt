package io.github.fermin214.moerise.presentation

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun inkAlpha(color: Int, alpha: Double): Int =
    (color and 0xffffff) or ((alpha.coerceIn(0.0, 1.0) * 255).roundToInt() shl 24)

internal fun inkMix(first: Double, second: Double, fraction: Double) = first + (second - first) * fraction
internal fun inkHash(value: Double): Double {
    val mixed = sin(value * 127.1 + 311.7) * 43758.5453123
    return mixed - floor(mixed)
}

internal fun inkNoise(value: Double): Double {
    val base = floor(value)
    val offset = value - base
    return inkMix(inkHash(base), inkHash(base + 1), offset * offset * (3 - 2 * offset))
}

internal fun inkFlow(value: Double) =
    inkNoise(value) * .62 + inkNoise(value * 2.13 + 7.3) * .28 + inkNoise(value * 4.31 + 19.1) * .10

internal class BoughPalette(dark: Boolean) {
    val paper = if (dark) 0x161715 else 0xf6f3ea
    val vignette = if (dark) inkAlpha(0x040504, .45) else inkAlpha(0xc6b9a0, .24)
    val speck = if (dark) inkAlpha(0xe8e0d0, .028) else inkAlpha(0x807460, .065)
    val fiber = if (dark) inkAlpha(0xd2ccc0, .024) else inkAlpha(0x746956, .048)
    val pulp = if (dark) inkAlpha(0xfff8e8, .012) else inkAlpha(0xb6a88e, .026)
    val wash = if (dark) 0x62726c else 0x747a74
    val ink = if (dark) 0x94a69f else 0x424844
    val deep = if (dark) 0xccdad3 else 0x202422
    val twig = if (dark) 0x82918b else 0x4a504c
    val moss = if (dark) 0xc6d4cc else 0x2c3430
    val bud = if (dark) intArrayOf(0xeccab2, 0xd6a488, 0xa8765c) else intArrayOf(0x98a6a1, 0x7a8a84, 0x586661)
    val redBud = if (dark) intArrayOf(0xf8e0ca, 0xe6b290, 0xc08060) else intArrayOf(0xe8947c, 0xd4684e, 0xb0442e)
    val petal = if (dark) intArrayOf(0xfff8ea, 0xeee2cc, 0xceba98) else intArrayOf(0xf2ceb8, 0xd86246, 0xb6402a)
    val calyx = if (dark) 0x68726c else 0x2e3431
    val stamen = if (dark) 0xb36f4f else 0x6e2b1e
    val anther = if (dark) 0xe7b983 else 0xe7c48b
    val label = if (dark) inkAlpha(0xdedace, .86) else inkAlpha(0x2e3230, .84)
    val ring = if (dark) inkAlpha(0xefe3ce, 1.0) else inkAlpha(0xb6402a, 1.0)
    val echo = if (dark) inkAlpha(0xe8d0ae, .52) else inkAlpha(0xb6402a, .48)
}

private class InkRandom(seed: Int) {
    private var state = seed
    fun next(): Double {
        state += 0x6D2B79F5
        var value = (state xor (state ushr 15)) * (state or 1)
        value = (value + (value xor (value ushr 7)) * (value or 61)) xor value
        return (value xor (value ushr 14)).toUInt().toDouble() / 4294967296.0
    }
}

internal class BoughAssets(val dark: Boolean) {
    val palette = BoughPalette(dark)
    val paper = paperTile()
    val tooth = paperTooth()
    val washDabs = doubleArrayOf(.34, .30, .36).mapIndexed { index, alpha -> dab(palette.wash, alpha, false, 1001 + index) }
    val inkDabs = doubleArrayOf(.58, .54, .62, .50).mapIndexed { index, alpha -> dab(palette.ink, alpha, true, 2001 + index) }
    val deepDabs = doubleArrayOf(.72, .68, .76).mapIndexed { index, alpha -> dab(palette.deep, alpha, true, 3001 + index) }
    val blossoms = List(4, ::blossom)
    val buds = listOf(bud(palette.bud, 0, 101), bud(palette.bud, 1, 202), bud(palette.bud, 2, 303),
        bud(intArrayOf(palette.bud[1], palette.bud[2], palette.calyx), 0, 404))
    val redBuds = listOf(bud(palette.redBud, 0, 505), bud(palette.redBud, 1, 606))

    private fun bitmap(size: Int, draw: (Canvas, Paint) -> Unit): Bitmap =
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            draw(Canvas(it), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        }

    private fun wrap(size: Int, draw: (Float, Float) -> Unit) {
        for (x in -size..size step size) for (y in -size..size step size) draw(x.toFloat(), y.toFloat())
    }

    private fun paperTile() = bitmap(320) { canvas, paint ->
        val random = InkRandom(if (dark) 7033 else 4011)
        val size = 320
        canvas.drawColor(inkAlpha(palette.paper, 1.0))
        repeat(36) {
            val bx = (random.next() * size).toFloat()
            val by = (random.next() * size).toFloat()
            val radius = (22 + random.next() * 42).toFloat()
            wrap(size) { ox, oy ->
                val x = bx + ox
                val y = by + oy
                if (x + radius >= 0 && x - radius <= size && y + radius >= 0 && y - radius <= size) {
                    paint.shader = RadialGradient(x, y, radius, palette.pulp, Color.TRANSPARENT, Shader.TileMode.CLAMP)
                    canvas.drawCircle(x, y, radius, paint)
                }
            }
        }
        paint.shader = null
        paint.color = palette.speck
        repeat(920) {
            val x = (random.next() * size).toFloat()
            val y = (random.next() * size).toFloat()
            val grain = (.5 + random.next() * 1.15).toFloat()
            wrap(size) { ox, oy -> canvas.drawRect(x + ox, y + oy, x + ox + grain, y + oy + grain, paint) }
        }
        paint.color = palette.fiber
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = .65f
        val fiber = Path()
        repeat(100) {
            val bx = (random.next() * size).toFloat()
            val by = (random.next() * size).toFloat()
            val length = 7 + random.next() * 22
            val angle = random.next() * 2 * PI
            val dx = (cos(angle) * length).toFloat()
            val dy = (sin(angle) * length).toFloat()
            val mx = dx * .5f + ((random.next() - .5) * 4).toFloat()
            val my = dy * .5f + ((random.next() - .5) * 4).toFloat()
            wrap(size) { ox, oy ->
                val x = bx + ox
                val y = by + oy
                fiber.rewind()
                fiber.moveTo(x, y)
                fiber.quadTo(x + mx, y + my, x + dx, y + dy)
                canvas.drawPath(fiber, paint)
            }
        }
    }

    private fun paperTooth() = bitmap(240) { canvas, paint ->
        val random = InkRandom(8191)
        repeat(1600) {
            val x = (random.next() * 240).toFloat()
            val y = (random.next() * 240).toFloat()
            paint.color = inkAlpha(0, .05 + random.next() * .14)
            val width = (1 + random.next() * 1.6).toFloat()
            val height = (.8 + random.next() * 1.3).toFloat()
            wrap(240) { ox, oy -> canvas.drawRect(x + ox, y + oy, x + ox + width, y + oy + height, paint) }
        }
        paint.color = inkAlpha(0, .12)
        paint.strokeWidth = .7f
        repeat(80) {
            val x = (random.next() * 240).toFloat()
            val y = (random.next() * 240).toFloat()
            val length = 5 + random.next() * 14
            val angle = random.next() * 2 * PI
            val dx = (cos(angle) * length).toFloat()
            val dy = (sin(angle) * length).toFloat()
            wrap(240) { ox, oy -> canvas.drawLine(x + ox, y + oy, x + ox + dx, y + oy + dy, paint) }
        }
    }

    private fun organic(cx: Double, cy: Double, rx: Double, ry: Double, lobes: Int, jitter: Double, random: InkRandom): Path {
        val x = FloatArray(lobes)
        val y = FloatArray(lobes)
        repeat(lobes) { index ->
            val angle = index * 2 * PI / lobes
            val ratio = 1 + (random.next() - .5) * jitter
            x[index] = (cx + cos(angle) * rx * ratio).toFloat()
            y[index] = (cy + sin(angle) * ry * ratio).toFloat()
        }
        return Path().apply {
            moveTo((x.last() + x.first()) / 2, (y.last() + y.first()) / 2)
            repeat(lobes) { index ->
                val next = (index + 1) % lobes
                quadTo(x[index], y[index], (x[index] + x[next]) / 2, (y[index] + y[next]) / 2)
            }
            close()
        }
    }

    private fun dab(color: Int, alpha: Double, edge: Boolean, seed: Int) = bitmap(64) { canvas, paint ->
        val random = InkRandom(seed)
        repeat(5) { layer ->
            val x = 32 + (random.next() - .5) * 7
            val y = 32 + (random.next() - .5) * 6
            val rx = (15 + random.next() * 8) * (1 - layer * .06)
            val ry = (11 + random.next() * 7) * (1 - layer * .06)
            val path = organic(x, y, rx, ry, 14, .34, random)
            paint.color = inkAlpha(color, alpha * (.26 + layer * .06))
            canvas.drawPath(path, paint)
            if (edge && layer < 2) {
                paint.style = Paint.Style.STROKE
                paint.color = inkAlpha(color, alpha * .28)
                paint.strokeWidth = 1.1f
                canvas.drawPath(path, paint)
                paint.style = Paint.Style.FILL
            }
        }
        paint.blendMode = BlendMode.DST_OUT
        repeat(28) {
            val x = (32 + (random.next() - .5) * 32).toFloat()
            val y = (32 + (random.next() - .5) * 24).toFloat()
            val size = (.6 + random.next() * 1.9).toFloat()
            paint.color = inkAlpha(0, .18 + random.next() * .36)
            canvas.drawCircle(x, y, size, paint)
        }
    }

    private fun blossom(variant: Int) = bitmap(120) { canvas, paint ->
        val radius = 39.6
        val random = InkRandom(9200 + variant * 97)
        canvas.translate(60f, 60f)
        paint.blendMode = if (dark) BlendMode.SRC_OVER else BlendMode.MULTIPLY
        repeat(5) { index ->
            val angle = index * 72 + (random.next() - .5) * .16 * 180 / PI
            val distance = radius * (.46 + (random.next() - .5) * .07)
            val rx = radius * (.48 + (random.next() - .5) * .08)
            val ry = radius * (.43 + (random.next() - .5) * .07)
            canvas.save()
            canvas.rotate(angle.toFloat())
            canvas.translate(distance.toFloat(), 0f)
            repeat(3) { layer ->
                val x = (random.next() - .5) * 1.4
                val y = (random.next() - .5) * 1.4
                val scale = 1 - layer * .05
                val stroke = organic(x, y, rx * scale, ry * scale, 12, .14, random)
                paint.shader = RadialGradient((-rx * .17).toFloat(), 0f, (rx * 1.05).toFloat(),
                    intArrayOf(inkAlpha(palette.petal[0], if (dark) .68 else .58), inkAlpha(palette.petal[1], if (dark) .60 else .52),
                        inkAlpha(palette.petal[1], if (dark) .54 else .48), inkAlpha(palette.petal[2], if (dark) .64 else .62)),
                    floatArrayOf(0f, .45f, .88f, 1f), Shader.TileMode.CLAMP)
                canvas.drawPath(stroke, paint)
            }
            paint.shader = null
            paint.color = inkAlpha(palette.petal[2], if (dark) .30 else .28)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = .9f
            canvas.drawPath(organic(0.0, 0.0, rx * .98, ry * .98, 12, .11, random), paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.BLACK
            canvas.restore()
        }
        paint.blendMode = BlendMode.SRC_OVER
        val center = (radius * .30).toFloat()
        paint.shader = RadialGradient(0f, 0f, center, intArrayOf(
            inkAlpha(palette.stamen, if (dark) .48 else .52), inkAlpha(palette.petal[0], .52), Color.TRANSPARENT),
            floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(0f, 0f, center, paint)
        paint.shader = null
        val count = 6 + variant % 3
        repeat(count) { index ->
            val angle = index * 2 * PI / count + (random.next() - .5) * .34
            val length = radius * (.28 + random.next() * .17)
            val x = (cos(angle) * length).toFloat()
            val y = (sin(angle) * length).toFloat()
            val path = Path().apply {
                moveTo((cos(angle) * 1.4).toFloat(), (sin(angle) * 1.4).toFloat())
                quadTo((cos(angle + .18) * length * .55).toFloat(), (sin(angle + .18) * length * .55).toFloat(), x, y)
            }
            paint.color = inkAlpha(palette.stamen, .78)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = .95f
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            paint.color = inkAlpha(if (index % 2 == 0) palette.anther else palette.stamen, .78)
            canvas.drawCircle(x, y, 1.55f, paint)
        }
    }

    private fun bud(colors: IntArray, style: Int, seed: Int) = bitmap(68) { canvas, paint ->
        val random = InkRandom(seed)
        fun dot(x: Double, y: Double, rx: Double, ry: Double, rotation: Double) {
            canvas.save()
            canvas.translate((34 + x).toFloat(), (34 + y).toFloat())
            canvas.rotate((rotation * 180 / PI).toFloat())
            paint.color = inkAlpha(palette.calyx, .76)
            canvas.drawPath(organic(-rx * .62, 0.0, rx * .52, ry * .58, 8, .25, random), paint)
            paint.color = Color.BLACK
            repeat(2) { layer ->
                val shape = organic(rx * .22 + (random.next() - .5) * 1.5, (random.next() - .5) * 1.4,
                    rx * (1 - layer * .12), ry * (1 - layer * .12), 10, .20, random)
                paint.shader = RadialGradient((rx * .16).toFloat(), (-ry * .15).toFloat(), (rx * 1.15).toFloat(),
                    intArrayOf(inkAlpha(colors[0], .72), inkAlpha(colors[1], .68), inkAlpha(colors[2], .76)),
                    floatArrayOf(0f, .65f, 1f), Shader.TileMode.CLAMP)
                canvas.drawPath(shape, paint)
            }
            paint.shader = null
            paint.strokeWidth = .8f
            paint.style = Paint.Style.STROKE
            paint.color = inkAlpha(colors[2], .26)
            canvas.drawPath(organic(rx * .22, 0.0, rx * .96, ry * .96, 10, .14, random), paint)
            paint.style = Paint.Style.FILL
            canvas.restore()
        }
        when (style) {
            2 -> {
                dot(-2.0, -8.2, 8.6, 7.0, -.46)
                dot(3.0, 7.8, 7.8, 6.4, .48)
                dot(6.0, -.5, 9.2, 7.6, .04)
            }
            1 -> {
                dot(-1.0, -6.2, 8.6, 7.0, -.36 + (random.next() - .5) * .12)
                dot(2.8, 6.0, 7.8, 6.4, .42 + (random.next() - .5) * .12)
            }
            else -> dot(1.0, 0.0, 9.8, 8.2, (random.next() - .5) * .14)
        }
    }
}
