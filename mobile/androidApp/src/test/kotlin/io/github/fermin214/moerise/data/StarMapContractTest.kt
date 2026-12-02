package io.github.fermin214.moerise.data

import io.github.fermin214.moerise.domain.*
import io.github.fermin214.moerise.presentation.boughRasterSize
import io.github.fermin214.moerise.presentation.decodeBough
import kotlin.test.*

internal fun boughContract(name: String): String =
    StarMapContractTest::class.java.getResourceAsStream("/contracts/map/$name.json")!!.bufferedReader().use { it.readText() }

class StarMapContractTest {
    @Test
    fun validatesThreeStatesAndRejectsMalformedGeometry() {
        for (status in listOf("ready", "empty", "disabled")) assertEquals(status, decodeBough(boughContract(status)).status)
        val ready = decodeBough(boughContract("ready"))
        val point = ready.points.single()
        assertFailsWith<IllegalArgumentException> { ready.copy(points = listOf(point, point)).validate() }
        assertFailsWith<IllegalArgumentException> { ready.copy(points = listOf(point.copy(x = Double.NaN))).validate() }
        assertFailsWith<IllegalArgumentException> { ready.copy(links = listOf(BoughLink(point.name, "memos/missing", .8))).validate() }
        assertEquals("MAP_INCOMPATIBLE", assertFailsWith<IllegalArgumentException> {
            decodeBough("""{"algorithm":"umap-balanced-v1","status":"ready","points":[]}""")
        }.message)
    }

    @Test
    fun filtersYearsAndLodBeforeHitTestingAndBoundsPhysicalPixels() {
        val ready = decodeBough(boughContract("ready"))
        val point = ready.points.single()
        val older = point.copy(name = "memos/older", year = 2023, lod = 2, x = point.x + 80)
        val scene = ready.copy(years = listOf(2023, 2026), points = listOf(point, older))
        val view = fitBough(scene.bounds, 390.0, 844.0, 1.0)
        val screen = view.screen(older.x, older.y, 390.0, 844.0)
        fun hit(bucket: Int, year: Int?, group: String? = null) =
            pickBough(visibleBoughPoints(scene, bucket, year, group), view, 390.0, 844.0, screen.x, screen.y, 1.0)
        assertNull(hit(0, null))
        assertNull(hit(2, 2026))
        assertNull(hit(2, null, "other"))
        assertEquals(older, hit(2, null))
        assertEquals(older, hit(0, 2023))
        assertEquals(BoughAppearance(.18, "red_bud"), boughAppearance(older, 2026, 2026, null, 2))
        val pan = view.transform(1.7, screen.x - 195.0, screen.y - 422.0, 17.0, -12.0, view.scale)
        val shifted = pan.screen(older.x, older.y, 390.0, 844.0)
        assertEquals(screen.x + 17, shifted.x, .0001)
        assertEquals(screen.y - 12, shifted.y, .0001)
        val phone = boughRasterSize(1080, 2400)
        assertEquals(1080, phone.width)
        assertEquals(2400, phone.height)
        val tablet = boughRasterSize(2560, 1600)
        assertTrue(tablet.width * tablet.height <= 2_600_000)
        assertEquals(2560.0 / 1600, tablet.width.toDouble() / tablet.height, .002)
    }
}
