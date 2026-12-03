package io.github.fermin214.moerise

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.tracing.Trace
import io.github.fermin214.moerise.data.CoreJson
import io.github.fermin214.moerise.data.sha256
import io.github.fermin214.moerise.domain.*
import io.github.fermin214.moerise.presentation.*
import kotlinx.coroutines.*
import kotlin.math.*

private fun fixedSnapshot(count: Int, revision: Int): StarMap {
    val years = (2022..2026).toList()
    val labels = List(5) { index -> BoughLabel("group-$index", "枝 $index", count / 5, (index - 2) * 90.0, -285.0, .25) }
    fun chain(startX: Double, startY: Double, endX: Double, endY: Double, bend: Double) = List(22) { index ->
        val t = index / 21.0
        val x = startX + (endX - startX) * t + sin(t * PI * 1.6) * bend
        val y = startY + (endY - startY) * t
        BoughChainPoint(x, y, atan2(endY - startY, endX - startX + cos(t * PI * 1.6) * bend * PI * 1.6), t, index % 7 == 0)
    }
    val trunk = BoughBranch("trunk", 0, "trunk", years.first(), 28.0, 10.0, 0.0, .18, 26, chain(25.0, 0.0, 0.0, -245.0, 17.0), skeleton = true)
    val limbs = labels.mapIndexed { index, label ->
        BoughBranch(label.id, 1, label.id, 2022, 13.0, 3.0, .18, .33, index * 33L,
            chain(7.0, -130.0 - index * 14, label.x * 1.35, label.y, 16.0), skeleton = true)
    }
    val twigs = List(95) { index ->
        val group = index % 5
        val origin = limbs[group].points[3 + index / 5]
        val angle = origin.angle + if (index % 2 == 0) .7 else -.7
        BoughBranch("twig-$index", if (index % 3 == 0) 3 else 2, labels[group].id, years[index / 5 % years.size],
            4.0, .7, .34, .58, index * 197L,
            chain(origin.x, origin.y, origin.x + cos(angle) * 100, origin.y + sin(angle) * 100, 7.0))
    }
    val points = List(count) { index ->
        val branch = twigs[index % twigs.size]
        val point = branch.points[3 + index / twigs.size % 18]
        BoughPoint("memos/fixture$index", "source$index", point.x + index % 3 - 1, point.y - 2.0,
            point.angle + PI / 2, index * .73, if (index % 251 == 0) 19.0 else 8.0,
            if (index % 251 == 0) "blossom" else "bud", branch.groupId, branch.year, 4,
            if (index % 251 == 0) 0 else index / 5 % 3, index % 12, .64, 40, listOf(branch.groupId))
    }
    return StarMap("ready", BoughAlgorithm, sha256("version$count-$revision".encodeToByteArray()),
        sha256("frame$count".encodeToByteArray()), revision.toLong(), years, listOf(trunk) + limbs + twigs,
        emptyList(), labels, points, emptyList(), BoughBounds(-370.0, 370.0, -425.0, 35.0), grouping = "tags").validate()
}

class StarBenchmarkActivity : ComponentActivity() {
    private var traceOpen = false
    private val traceCookie = System.identityHashCode(this)

    private fun beginSceneTrace() {
        finishSceneTrace()
        Trace.beginAsyncSection("star_scene_ready", traceCookie)
        traceOpen = true
    }

    private fun finishSceneTrace() {
        if (traceOpen) {
            Trace.endAsyncSection("star_scene_ready", traceCookie)
            traceOpen = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        beginSceneTrace()
        super.onCreate(savedInstanceState)
        val count = intent.getIntExtra("points", 1000).also { require(it in setOf(1000, 5000)) }
        val dark = intent.getBooleanExtra("dark", false)
        setContent {
            MaterialTheme {
                var revision by remember { mutableIntStateOf(1) }
                var state by remember { mutableStateOf(StarMapState()) }
                var drawnVersion by remember { mutableLongStateOf(0) }
                val focus = remember { FocusRequester() }
                LaunchedEffect(revision) {
                    if (revision > 1) beginSceneTrace()
                    val body = withContext(Dispatchers.Default) { CoreJson.encodeToString(StarMap.serializer(), fixedSnapshot(count, revision)) }
                    Trace.setCounter("moerise_map_body_bytes", body.encodeToByteArray().size)
                    val map = withContext(Dispatchers.Default) {
                        Trace.beginSection("star_scene_parse")
                        try { decodeBough(body) } finally { Trace.endSection() }
                    }
                    state = state.copy(snapshot = map)
                }
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            val point = state.snapshot?.points?.firstOrNull()
                            val view = state.view
                            if (point != null && view != null) state = state.copy(view =
                                view.copy(x = point.x, y = point.y, scale = state.fitScale * 1.8))
                        }, modifier = Modifier.semantics { contentDescription = "scene_closeup" }) { Text("近景") }
                        TextButton(onClick = {
                            state = state.copy(focusYear = if (state.focusYear == null) 2023 else null)
                        }, modifier = Modifier.semantics { contentDescription = "scene_year" }) { Text("年份") }
                        TextButton(onClick = { revision++ },
                            modifier = Modifier.semantics { contentDescription = "scene_refresh" }) { Text("刷新") }
                    }
                    Text("$count", modifier = Modifier.semantics { contentDescription = "scene_ready_$drawnVersion" })
                    Box(Modifier.weight(1f).fillMaxWidth().semantics { contentDescription = "scene_canvas" }) {
                        val map = state.snapshot
                        if (map != null) BoughCanvas(state, Strings(UiLanguage.CHINESE), dark, { 1.0 }, focus,
                            onSize = { width, height, density ->
                                val fitted = fitBough(map.bounds, width, height, density)
                                state = state.copy(view = fitted, fitScale = fitted.scale)
                            },
                            onTransform = { factor, x, y, dx, dy ->
                                state = state.copy(view = state.view?.transform(factor, x, y, dx, dy, state.fitScale))
                            },
                            onGroup = {}, onPick = {}, onFit = {}, onRefresh = {},
                            onDrawn = {
                                if (drawnVersion != map.projectionRevision) {
                                    drawnVersion = map.projectionRevision
                                    finishSceneTrace()
                                    reportFullyDrawn()
                                }
                            })
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        finishSceneTrace()
        super.onDestroy()
    }
}
