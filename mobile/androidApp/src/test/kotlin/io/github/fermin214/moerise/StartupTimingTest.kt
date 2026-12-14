package io.github.fermin214.moerise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StartupTimingTest {
    @Test
    fun coldLaunchUsesProcessStartWhenActivityOpensPromptly() {
        val started = resolveStartupTimestamp(
            firstActivity = true,
            startedAuthenticated = true,
            processStartElapsed = 10_000L,
            activityCreateElapsed = 10_180L,
            nowElapsed = 10_420L,
            nowWall = 1_700_000_000_420L,
        )
        assertEquals(1_700_000_000_000L, started)
    }

    @Test
    fun prewarmedBackgroundProcessUsesActivityCreateTime() {
        val started = resolveStartupTimestamp(
            firstActivity = true,
            startedAuthenticated = true,
            processStartElapsed = 1_000L,
            activityCreateElapsed = 45_000L,
            nowElapsed = 45_260L,
            nowWall = 1_700_000_045_260L,
        )
        assertEquals(1_700_000_045_000L, started)
    }

    @Test
    fun unauthenticatedOrRecreatedActivitySkipsColdStartupMeasurement() {
        assertNull(
            resolveStartupTimestamp(
                firstActivity = true,
                startedAuthenticated = false,
                processStartElapsed = 10_000L,
                activityCreateElapsed = 10_120L,
                nowElapsed = 32_000L,
                nowWall = 1_700_000_032_000L,
            ),
        )
        assertNull(
            resolveStartupTimestamp(
                firstActivity = false,
                startedAuthenticated = true,
                processStartElapsed = 10_000L,
                activityCreateElapsed = 10_120L,
                nowElapsed = 10_300L,
                nowWall = 1_700_000_010_300L,
            ),
        )
    }
}
