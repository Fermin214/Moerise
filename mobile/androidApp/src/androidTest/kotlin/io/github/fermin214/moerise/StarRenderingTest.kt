package io.github.fermin214.moerise

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.fermin214.moerise.domain.*
import io.github.fermin214.moerise.presentation.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.atan2
import kotlin.math.sin
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StarRenderingTest {
    @get:Rule val compose = fixtureComposeRule()

    @Test
    fun inkSceneRendersBothThemesAndPicksOnlyTheFocusedYear() {
        val map = scene()
        val state = mutableStateOf(StarMapState(snapshot = map))
        val dark = mutableStateOf(false)
        val draws = AtomicInteger()
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val current = state.value
                BoughCanvas(current, Strings(UiLanguage.CHINESE), dark.value, { 1.0 }, remember { FocusRequester() },
                    onSize = { width, height, density ->
                        val fit = fitBough(map.bounds, width, height, density)
                        state.value = state.value.copy(view = fit, fitScale = fit.scale)
                    }, onTransform = { factor, x, y, dx, dy ->
                        state.value = state.value.copy(view = current.view?.transform(factor, x, y, dx, dy, current.fitScale))
                    }, onGroup = {}, onPick = { state.value = state.value.copy(selected = it) },
                    onFit = {}, onRefresh = {}, onDrawn = { draws.incrementAndGet() })
            }
        }
        val field = compose.onNodeWithTag("bough_canvas")
        compose.waitUntil(20_000) { draws.get() > 0 }
        val light = field.captureToImage().asAndroidBitmap()
        check(android.graphics.Color.red(light.getPixel(3, 3)) > 180)
        compose.onNodeWithTag("map_point_memos/0").performClick()
        compose.runOnIdle {
            check(state.value.selected == "memos/0")
            state.value = state.value.copy(focusYear = 2023, selected = null)
            dark.value = true
        }
        compose.onNodeWithTag("map_point_memos/0").assertDoesNotExist()
        compose.onNodeWithTag("map_point_memos/1").performClick()
        compose.waitUntil(20_000) { draws.get() > 1 }
        val ink = field.captureToImage().asAndroidBitmap()
        check(android.graphics.Color.red(ink.getPixel(3, 3)) < 45)
        val fit = compose.runOnIdle { state.value.view!! }
        field.performTouchInput { swipe(centerLeft + Offset(25f, 0f), centerRight - Offset(25f, 0f), 300) }
        compose.runOnIdle {
            check(state.value.view!!.x != fit.x)
            check(state.value.selected == "memos/1")
        }
    }

    private fun scene(): StarMap {
        fun branch(id: String, year: Int, depth: Int, endX: Double, endY: Double) =
            BoughBranch(id, depth, if (depth == 0) "trunk" else id, year, 12.0, 1.1, .1, .6, year.toLong(),
                List(15) { index ->
                    val t = index / 14.0
                    BoughChainPoint(endX * t + sin(t * 8) * 14, endY * t, atan2(endY, endX), t, index == 7)
                }, skeleton = depth == 0)
        val labels = listOf(BoughLabel("first", "春", 1, 90.0, -170.0, .6), BoughLabel("second", "秋", 1, -110.0, -105.0, .6))
        val branches = listOf(branch("trunk", 2023, 0, -20.0, -195.0),
            branch("first", 2026, 2, 110.0, -180.0), branch("second", 2023, 2, -112.0, -130.0))
        val points = labels.mapIndexed { index, label -> BoughPoint("memos/$index", "hash-$index",
            label.x - 9, label.y + 14, -.9, .3, 18.0, "blossom", label.id, if (index == 0) 2026 else 2023,
            4, if (index == 0) 0 else 2, index, .7, 20, emptyList(), excerpt = "Note $index") }
        return StarMap("ready", BoughAlgorithm, "a".repeat(64), "b".repeat(64), 1, listOf(2023, 2026),
            branches, emptyList(), labels, points, emptyList(), BoughBounds(-140.0, 140.0, -225.0, 25.0), grouping = "seasons")
    }
}
