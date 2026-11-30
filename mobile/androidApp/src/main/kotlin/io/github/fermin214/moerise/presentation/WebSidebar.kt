package io.github.fermin214.moerise.presentation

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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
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
) {
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxHeight().safeDrawingPadding().padding(12.dp)) {
        Row(Modifier.fillMaxWidth().height(44.dp).padding(start = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            BrandTitle(Modifier.weight(1f))
            LightIconButton(WebIcon.Close, strings.text("关闭导航", "Close navigation"), onClose)
        }
            Column(Modifier.weight(1f).fillMaxWidth().testTag("sidebar_scroll").verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SidebarCalendar(month, filters.calendar, strings, onMonth, onDate, selectedDate, today)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    listOf(
                        Triple("home", strings.text("主页", "Home"), WebIcon.Home),
                        Triple("review", strings.text("回顾", "Review"), WebIcon.Review),
                        Triple("walk", strings.text("漫步", "Walk"), WebIcon.Walk),
                        Triple("map", strings.text("观星", "Stargazing"), WebIcon.Map),
                        Triple("archive", strings.text("归档", "Archive"), WebIcon.Archive),
                    ).filter { it.first != "map" || stargazingEnabled }.forEach { (target, label, icon) ->
                        SidebarEntry(label, icon, page == target, Modifier.testTag("nav_$target")) { onNavigate(target) }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(strings.text("标签", "Tags"), fontSize = 13.sp, color = MoeriseColors.Muted,
                        modifier = Modifier.padding(start = 10.dp))
                    filters.tags.sortedWith(compareByDescending<TagCount> { it.tag in selectedTags }.thenByDescending { it.count }).forEach { tag ->
                        val active = tag.tag in selectedTags
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .background(if (active) MoeriseColors.SelectedWash else Color.Transparent)
                            .semantics { selected = active }
                            .clickable(role = Role.Button) { onTag(tag.tag) }.heightIn(min = 44.dp).padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("#${tag.tag.removePrefix("#")}", fontSize = 13.sp,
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
    AlertDialog(
        onDismissRequest = onDismiss, modifier = Modifier.platformTestTags(),
        title = { Text(if (counts == null) strings.text("退出登录？", "Sign out?")
            else strings.text("确认清除本地数据并退出？", "Delete local data and sign out?"), Modifier.testTag("logout_title")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(clearLocal || counts != null) }, enabled = !busy,
                modifier = Modifier.testTag("logout_confirm"), colors = ButtonDefaults.textButtonColors(
                    contentColor = if (clearLocal || counts != null) MoeriseColors.Danger else MaterialTheme.colorScheme.primary)) {
                Text(when {
                    counts != null -> strings.text("清除并退出", "Delete and sign out")
                    clearLocal -> strings.text("确认清除并退出", "Confirm deletion and sign out")
                    else -> strings.text("退出登录", "Sign out")
                })
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(strings.text("取消", "Cancel")) }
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

@Composable
private fun SidebarCalendar(
    month: String, calendar: CalendarPage?, strings: Strings, onMonth: (String) -> Unit, onDate: (String) -> Unit,
    selectedDate: String, today: String,
) {
    val grid = monthGrid(month)
    val counts = calendar?.days.orEmpty().associate { it.date to it.count }
    val heading = strings.text("${grid.year}年${grid.month}月", "${grid.year}-${grid.month.toString().padStart(2, '0')}")
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(heading, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Medium, color = MoeriseColors.BrandInk,
                modifier = Modifier.weight(1f).padding(start = 6.dp))
            LightIconButton(WebIcon.ChevronLeft, strings.text("上个月", "Previous month"), { onMonth(shiftMonth(month, -1)) }, glyphSize = 16.dp)
            LightIconButton(WebIcon.ChevronRight, strings.text("下个月", "Next month"), { onMonth(shiftMonth(month, 1)) }, glyphSize = 16.dp)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            strings.text("一,二,三,四,五,六,日", "M,T,W,T,F,S,S").split(',').forEach {
                Box(Modifier.weight(1f).height(18.dp), contentAlignment = Alignment.Center) {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MoeriseColors.InkColophon)
                }
            }
        }
        val cells = ((grid.offset + grid.days + 6) / 7) * 7
        Column(Modifier.motionEnter(month, distance = -5f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for (row in 0 until cells / 7) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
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
}
