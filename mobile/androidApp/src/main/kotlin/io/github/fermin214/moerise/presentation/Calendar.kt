package io.github.fermin214.moerise.presentation

data class MonthGrid(val year: Int, val month: Int, val days: Int, val offset: Int)

fun displayLocalTimelineTime(epochMillis: Long, timezone: String, today: String = serviceToday(timezone), english: Boolean): String =
    if (epochMillis > 0) displayTimelineTime(java.time.Instant.ofEpochMilli(epochMillis).toString(), timezone, today, english) else ""
