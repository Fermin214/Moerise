package io.github.fermin214.moerise.presentation

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun WebSidebar(
    page: String, strings: Strings, userName: String, filters: SearchState, month: String,
    onClose: () -> Unit, onNavigate: (String) -> Unit,
    onMonth: (String) -> Unit, onDate: (String) -> Unit, onTag: (String) -> Unit,
    selectedTags: Set<String> = emptySet(), selectedDate: String = "",
    today: String = "", stargazingEnabled: Boolean = true,
    scroll: ScrollState = rememberScrollState(),
) {
    Column(Modifier.fillMaxHeight().safeDrawingPadding().padding(12.dp)) {
        Row(Modifier.fillMaxWidth().height(44.dp).padding(start = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            BrandTitle(Modifier.weight(1f))
            LightIconButton(WebIcon.Close, strings.text("关闭导航", "Close navigation"), onClose)
        }
            Column(Modifier.weight(1f).fillMaxWidth().testTag("sidebar_scroll").verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SidebarCalendar(month, filters.calendar, filters.calendarSummary, strings, onMonth, onDate, selectedDate, today)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    listOf(
                        Triple("home", strings.text("随笔", "Notes"), WebIcon.Home),
                        Triple("review", strings.text("回顾", "Review"), WebIcon.Review),
                        Triple("walk", strings.text("漫步", "Walk"), WebIcon.Walk),
                        Triple("map", strings.text("折枝", "Bough"), WebIcon.Map),
                        Triple("archive", strings.text("归档", "Archive"), WebIcon.Archive),
                    ).filter { it.first != "map" || stargazingEnabled }.forEach { (target, label, icon) ->
                        SidebarEntry(label, icon, page == target, Modifier.testTag("nav_$target")) { onNavigate(target) }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(strings.text("标签", "Tags"), fontSize = 13.sp, color = MoeriseColors.Muted,
                        modifier = Modifier.padding(start = 10.dp))
                    filters.tags.sortedWith(compareByDescending<TagCount> { it.count }.thenBy { it.tag }).forEach { tag ->
                        val active = tag.tag in selectedTags
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .background(if (active) MoeriseColors.SelectedWash else Color.Transparent)
                            .semantics { selected = active }
                            .clickable(role = Role.Button) { onTag(tag.tag) }.heightIn(min = 44.dp).padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(tag.tag.removePrefix("#"), fontSize = 13.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) MoeriseColors.Accent else MoeriseColors.Ink,
                                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(tag.count.toString(), fontSize = 13.sp, color = MoeriseColors.Muted)
                        }
                    }
                    if (filters.filtersLoading && filters.tags.isEmpty()) LinearProgressIndicator(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(2.dp))
                    filters.filtersError?.let {
                        Text(searchError(it, strings), fontSize = 13.sp, color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 10.dp))
                    }
                }
            }
            Column(Modifier.fillMaxWidth().background(MoeriseColors.Paper).testTag("sidebar_account")) {
                HorizontalDivider(color = MoeriseColors.Line)
                val settings = strings.text("设置", "Settings")
                val active = page == "settings"
                val color = if (active) MoeriseColors.Accent else MoeriseColors.Ink
                Row(Modifier.padding(top = 8.dp).testTag("nav_settings").fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (active) MoeriseColors.SelectedWash else Color.Transparent)
                    .clickable(role = Role.Button, onClickLabel = settings) { onNavigate("settings") }
                    .semantics { contentDescription = settings; selected = active }
                    .heightIn(min = 44.dp).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WebIcon(WebIcon.User, tint = color)
                    Text(userName.removePrefix("users/"), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = color, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f))
                    WebIcon(WebIcon.Settings, tint = color)
                }
            }
    }
}

@Composable
internal fun LogoutDialog(
    state: LogoutState, busy: Boolean, strings: Strings, onConfirm: (Boolean) -> Unit, onDismiss: () -> Unit,
) {
    var clearLocal by remember(state.account) { mutableStateOf(false) }
    val counts = state.counts
    PaperPrompt(
        title = if (counts == null) strings.text("退出登录？", "Sign out?")
            else strings.text("确认清除本地数据并退出？", "Delete local data and sign out?"),
        onDismiss = { if (!busy) onDismiss() }, titleModifier = Modifier.testTag("logout_title"),
        body = {
                if (counts == null) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("logout_clear_local")
                        .toggleable(clearLocal, enabled = !busy, role = Role.Checkbox) { clearLocal = it },
                        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        LogoutCheckmark(clearLocal)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(strings.text("同时清除本机数据", "Also clear local data"), Modifier.testTag("logout_clear_label"),
                                color = MoeriseColors.Ink, style = MaterialTheme.typography.bodyMedium)
                            Text(strings.text("含草稿、待发笔记与缓存，不影响服务器", "Includes drafts, queued notes and cache. Server data stays."),
                                color = MoeriseColors.Muted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } else {
                    Text(strings.text("待发笔记 ${counts.queued} 条、冲突副本 ${counts.conflicts} 条、暂存附件 ${counts.attachments} 个。",
                        "${counts.queued} queued notes, ${counts.conflicts} conflict copies, ${counts.attachments} staged attachments."),
                        modifier = Modifier.testTag("logout_cleanup_counts"))
                }
                state.error?.let {
                    Text(if (it == "LOCAL_REMOVE_FAILED") editorError(it, strings)
                        else strings.text("退出登录失败，请重试。", "Could not sign out. Try again."), color = MaterialTheme.colorScheme.error)
                }
        },
        actions = {
            PaperPromptAction(strings.text("取消", "Cancel"), onDismiss, enabled = !busy)
            PaperPromptAction(when {
                    counts != null -> strings.text("清除并退出", "Delete and sign out")
                    clearLocal -> strings.text("确认清除并退出", "Confirm deletion and sign out")
                    else -> strings.text("退出登录", "Sign out")
                }, { onConfirm(clearLocal || counts != null) }, Modifier.testTag("logout_confirm"),
                enabled = !busy, primary = true, danger = clearLocal || counts != null)
        },
    )
}

@Composable
private fun LogoutCheckmark(checked: Boolean) {
    val border = if (checked) MoeriseColors.Accent else MoeriseColors.FieldBorder
    val ink = MoeriseColors.OnAccent
    Canvas(Modifier.size(18.dp).testTag("logout_checkmark")) {
        val line = 1.5.dp.toPx()
        val inset = if (checked) 0f else line / 2f
        drawRoundRect(border, Offset(inset, inset), Size(size.width - 2 * inset, size.height - 2 * inset),
            CornerRadius(3.dp.toPx()), style = if (checked) androidx.compose.ui.graphics.drawscope.Fill else Stroke(line))
        if (checked) {
            val joint = Offset(size.width * .42f, size.height * .67f)
            drawLine(ink, Offset(size.width * .24f, size.height * .49f), joint, line, StrokeCap.Round)
            drawLine(ink, joint, Offset(size.width * .78f, size.height * .33f), line, StrokeCap.Round)
        }
    }
}

@Composable
private fun SidebarEntry(
    label: String, icon: WebIcon, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .background(if (selected) MoeriseColors.SelectedWash else Color.Transparent)
        .semantics { this.selected = selected }
        .clickable(role = Role.Button, onClick = onClick).heightIn(min = 44.dp).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val color = if (selected) MoeriseColors.Accent else MoeriseColors.Ink
        WebIcon(icon, tint = color)
        Text(label, fontSize = 15.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, color = color)
    }
}

private enum class CalendarPickerMode { Day, Month, Year }

private val englishShortMonths = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

@Composable
private fun SidebarCalendar(
    month: String, calendar: CalendarPage?, summary: CalendarSummary, strings: Strings,
    onMonth: (String) -> Unit, onDate: (String) -> Unit, selectedDate: String, today: String,
) {
    val grid = monthGrid(month)
    val currentMonth = today.takeIf { it.length >= 7 }?.substring(0, 7).orEmpty()
    val currentYear = currentMonth.take(4).toIntOrNull() ?: grid.year
    val currentMonthNumber = currentMonth.drop(5).toIntOrNull() ?: grid.month
    var mode by remember { mutableStateOf(CalendarPickerMode.Day) }
    var pickerYear by remember(grid.year) { mutableIntStateOf(grid.year) }
    var yearPageStart by remember(grid.year) { mutableIntStateOf((grid.year / 12) * 12) }
    val offCurrent = when (mode) {
        CalendarPickerMode.Day -> currentMonth.isNotEmpty() && month != currentMonth
        CalendarPickerMode.Month -> currentMonth.isNotEmpty() && (pickerYear != currentYear || month != currentMonth)
        CalendarPickerMode.Year -> currentMonth.isNotEmpty() && (month != currentMonth || currentYear !in yearPageStart..(yearPageStart + 11))
    }
    val titleText = when (mode) {
        CalendarPickerMode.Day -> strings.text("${grid.year}年${grid.month}月", "${java.time.Month.of(grid.month).getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)} ${grid.year}")
        CalendarPickerMode.Month -> strings.text("${pickerYear}年", pickerYear.toString())
        CalendarPickerMode.Year -> "$yearPageStart–${yearPageStart + 11}"
    }
    val titleActionLabel = when (mode) {
        CalendarPickerMode.Day -> strings.text("选择年月", "Choose month and year")
        CalendarPickerMode.Month -> strings.text("选择年份", "Choose year")
        CalendarPickerMode.Year -> strings.text("返回选月", "Back to months")
    }
    val prevLabel = when (mode) {
        CalendarPickerMode.Day -> strings.text("上个月", "Previous month")
        CalendarPickerMode.Month -> strings.text("上一年", "Previous year")
        CalendarPickerMode.Year -> strings.text("上十二年", "Previous 12 years")
    }
    val nextLabel = when (mode) {
        CalendarPickerMode.Day -> strings.text("下个月", "Next month")
        CalendarPickerMode.Month -> strings.text("下一年", "Next year")
        CalendarPickerMode.Year -> strings.text("下十二年", "Next 12 years")
    }
    val canGoBack = when (mode) {
        CalendarPickerMode.Day -> grid.year > 1000 || grid.month > 1
        CalendarPickerMode.Month -> pickerYear > 1000
        CalendarPickerMode.Year -> yearPageStart > 1000
    }
    val canGoForward = when (mode) {
        CalendarPickerMode.Day -> grid.year < 9999 || grid.month < 12
        CalendarPickerMode.Month -> pickerYear < 9999
        CalendarPickerMode.Year -> yearPageStart < 9988
    }
    val titleStyle = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.Medium)
    val todayStyle = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium)
    val titleHeight = with(LocalDensity.current) { maxOf(44.dp, titleStyle.lineHeight.toDp() * 2) }
    val title: @Composable (Modifier) -> Unit = { modifier ->
        Box(
            modifier.clip(RoundedCornerShape(6.dp))
                .clickable(role = Role.Button, onClickLabel = titleActionLabel) {
                    mode = when (mode) {
                        CalendarPickerMode.Day -> { pickerYear = grid.year; CalendarPickerMode.Month }
                        CalendarPickerMode.Month -> { yearPageStart = ((pickerYear / 12) * 12).coerceIn(1000, 9988); CalendarPickerMode.Year }
                        CalendarPickerMode.Year -> CalendarPickerMode.Month
                    }
                }
                .testTag("calendar_title")
                .heightIn(min = titleHeight)
                .padding(start = 10.dp, end = 2.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(titleText, style = titleStyle, color = MoeriseColors.BrandInk)
        }
    }
    val controls: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (offCurrent) {
                Box(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .clickable(role = Role.Button) {
                            mode = CalendarPickerMode.Day
                            onMonth(currentMonth)
                        }
                        .testTag("calendar_this_month")
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(strings.text("本月", "Today"), style = todayStyle, color = MoeriseColors.Accent)
                }
            }
            LightIconButton(WebIcon.ChevronLeft, prevLabel, {
                when (mode) {
                    CalendarPickerMode.Day -> onMonth(shiftMonth(month, -1))
                    CalendarPickerMode.Month -> pickerYear -= 1
                    CalendarPickerMode.Year -> yearPageStart = (yearPageStart - 12).coerceAtLeast(1000)
                }
            }, enabled = canGoBack, glyphSize = 16.dp)
            LightIconButton(WebIcon.ChevronRight, nextLabel, {
                when (mode) {
                    CalendarPickerMode.Day -> onMonth(shiftMonth(month, 1))
                    CalendarPickerMode.Month -> pickerYear += 1
                    CalendarPickerMode.Year -> yearPageStart = (yearPageStart + 12).coerceAtMost(9988)
                }
            }, enabled = canGoForward, glyphSize = 16.dp)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val measurer = rememberTextMeasurer()
            val oneRowWidth = with(LocalDensity.current) {
                val monthWidth = measurer.measure(strings.text("9999年12月", "September"), style = titleStyle).size.width
                val yearWidth = measurer.measure("9999–9999", style = titleStyle).size.width
                val todayWidth = measurer.measure(strings.text("本月", "Today"), style = todayStyle).size.width
                (maxOf(monthWidth, yearWidth) + todayWidth).toDp() + 108.dp
            }
            if (maxWidth < oneRowWidth) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                    title(Modifier.fillMaxWidth())
                    controls()
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    title(Modifier.weight(1f))
                    controls()
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
            val rows = (grid.offset + grid.days + 6) / 7
            val dayHeight = 18.dp + (maxWidth - 24.dp) / 7 * rows + 4.dp * rows
            Column(Modifier.heightIn(min = maxOf(dayHeight, 190.dp))) {
                when (mode) {
                    CalendarPickerMode.Day -> {
                        val counts = calendar?.days.orEmpty().associate { it.date to it.count }
                        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            strings.text("一,二,三,四,五,六,日", "M,T,W,T,F,S,S").split(',').forEach {
                                Box(Modifier.weight(1f).height(18.dp), contentAlignment = Alignment.Center) {
                                    Text(it, style = MaterialTheme.typography.labelSmall, color = MoeriseColors.InkColophon)
                                }
                            }
                        }
                        val cells = ((grid.offset + grid.days + 6) / 7) * 7
                        Column(Modifier.motionEnter(month, distance = -5f, animateInitial = false), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (row in 0 until cells / 7) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (column in 0..6) {
                                    val day = row * 7 + column - grid.offset + 1
                                    val valid = day in 1..grid.days
                                    val date = "$month-${day.toString().padStart(2, '0')}"
                                    val count = counts[date] ?: 0
                                    Surface(Modifier.weight(1f).aspectRatio(1f)
                                        .then(if (valid) Modifier.clickable { onDate(date) }.semantics {
                                            selected = selectedDate == date
                                            contentDescription = "$date, $count " + strings.text("条笔记", "notes")
                                        } else Modifier),
                                        shape = RoundedCornerShape(6.dp),
                                        color = if (selectedDate == date) MoeriseColors.Accent else if (count > 1) MoeriseColors.HeatmapMedium
                                            else if (count > 0) MoeriseColors.HeatmapLight else Color.Transparent) {
                                        Box(contentAlignment = Alignment.Center) {
                                            if (valid) Text(day.toString(), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                                color = if (selectedDate == date) MoeriseColors.OnAccent else if (count > 0) MoeriseColors.Accent else MoeriseColors.InkColophon,
                                                fontWeight = if (date == today) FontWeight.SemiBold else if (count > 0) FontWeight.Medium else FontWeight.Normal)
                                            if (valid && date == today) {
                                                val dotColor = if (selectedDate == date) MoeriseColors.OnAccent else MoeriseColors.Accent
                                                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp)
                                                    .size(3.dp).background(dotColor, CircleShape))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    CalendarPickerMode.Month -> {
                        Column(Modifier.padding(top = 6.dp, bottom = 4.dp).motionEnter("m-$pickerYear", distance = -5f, animateInitial = false),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (row in 0..3) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (col in 0..2) {
                                    val m = row * 3 + col + 1
                                    val ym = "${pickerYear.toString().padStart(4, '0')}-${m.toString().padStart(2, '0')}"
                                    val count = summary.months[ym] ?: 0
                                    val isSelected = pickerYear == grid.year && m == grid.month
                                    val isCurrent = pickerYear == currentYear && m == currentMonthNumber
                                    val label = strings.text("${m}月", englishShortMonths[m - 1])
                                    CalendarCompactChipCell(
                                        label = label,
                                        description = "$ym, $count " + strings.text("条笔记", "notes"),
                                        selected = isSelected,
                                        current = isCurrent,
                                        heat = if (count >= 5) 2 else if (count > 0) 1 else 0,
                                        modifier = Modifier.weight(1f).testTag("calendar_month_$ym"),
                                        onClick = {
                                            mode = CalendarPickerMode.Day
                                            onMonth(ym)
                                        },
                                    )
                                }
                            }
                        }
                    }
                    CalendarPickerMode.Year -> {
                        Column(Modifier.padding(top = 6.dp, bottom = 4.dp).motionEnter("y-$yearPageStart", distance = -5f, animateInitial = false),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (row in 0..3) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (col in 0..2) {
                                    val y = yearPageStart + row * 3 + col
                                    val count = summary.years[y] ?: 0
                                    val isSelected = y == grid.year
                                    val isCurrent = y == currentYear
                                    CalendarCompactChipCell(
                                        label = y.toString(),
                                        description = "$y, $count " + strings.text("条笔记", "notes"),
                                        selected = isSelected,
                                        current = isCurrent,
                                        heat = if (count >= 20) 2 else if (count > 0) 1 else 0,
                                        modifier = Modifier.weight(1f).testTag("calendar_year_$y"),
                                        onClick = {
                                            pickerYear = y
                                            mode = CalendarPickerMode.Month
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarCompactChipCell(
    label: String, description: String, selected: Boolean, current: Boolean, heat: Int,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val background = when {
        selected -> MoeriseColors.Accent
        heat >= 2 -> MoeriseColors.HeatmapMedium
        heat >= 1 -> MoeriseColors.HeatmapLight
        else -> Color.Transparent
    }
    val textColor = when {
        selected -> MoeriseColors.OnAccent
        current || heat > 0 -> MoeriseColors.Accent
        else -> MoeriseColors.InkColophon
    }
    val dotColor = if (selected) MoeriseColors.OnAccent else MoeriseColors.Accent
    Box(
        modifier.height(42.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                this.selected = selected
                contentDescription = description
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.width(48.dp).height(28.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(background),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = textColor,
                fontWeight = if (current) FontWeight.SemiBold else if (selected || heat > 0) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
            )
            if (current) {
                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp)
                    .size(3.dp).background(dotColor, CircleShape))
            }
        }
    }
}
