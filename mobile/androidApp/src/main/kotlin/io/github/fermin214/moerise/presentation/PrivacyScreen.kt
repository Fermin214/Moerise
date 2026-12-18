package io.github.fermin214.moerise.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp

@Composable
private fun ShareChoice(checked: Boolean, allowed: Boolean, strings: Strings, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled && allowed, role = Role.Switch, onValueChange = change)
        .heightIn(min = 48.dp).testTag("privacy_share"), verticalAlignment = Alignment.CenterVertically) {
        val label = strings.text("分享使用与故障统计", "Share usage and error statistics")
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MoeriseColors.Ink)
        PaperSwitch(checked, label, Modifier.testTag("privacy_switch_track"), enabled = enabled && allowed)
    }
    Text(if (allowed) strings.text(
        "仅发送按日汇总的使用与故障计数（保留 30 天），不含笔记与搜索内容。",
        "Sends only daily usage and failure totals (kept for 30 days), never your notes or searches.")
        else strings.text("此实例禁止发送统计。", "This instance disables statistics sharing."),
        style = MaterialTheme.typography.bodySmall, color = MoeriseColors.Muted)
}

@Composable
private fun Feedback(strings: Strings) {
    val uri = LocalUriHandler.current
    TextButton({ uri.openUri("https://github.com/Fermin214/Moerise/issues") }) {
        Text(strings.text("反馈问题", "Report an issue"))
    }
}

@Composable
fun WelcomeDialog(controller: PrivacyController, strings: Strings) {
    val state by controller.state.collectAsState()
    if (!state.welcome) return
    var checked by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    if (details) {
        InformationOverlay(strings.text("统计说明", "About statistics"), strings, { details = false }, "privacy_details") {
            Column(Modifier.verticalScroll(rememberScrollState())) { PrivacyDetails(strings); Feedback(strings) }
        }
        return
    }
    PaperPrompt(strings.text("欢迎使用 Moerise", "Welcome to Moerise"), { controller.choose(false) }, body = {
            Text(strings.text("Moerise 还在持续完善中，欢迎反馈问题和建议。", "Moerise is still improving. Your feedback and suggestions are welcome."))
            ShareChoice(checked && state.allowed != false && !state.choiceSaveFailed, state.allowed != false, strings,
                enabled = !state.choiceSaveFailed) { checked = it }
            if (state.choiceSaveFailed) PrivacyChoiceRetry(controller, strings)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Feedback(strings)
                TextButton({ details = true }) { Text(strings.text("查看统计说明", "About statistics")) }
            }
        }, actions = {
            WebAction(strings.text("进入 Moerise", "Enter Moerise"), { controller.choose(checked) },
                enabled = !state.choiceSaveFailed, modifier = Modifier.testTag("welcome_enter"))
        })
}

@Composable
private fun PrivacyDetails(strings: Strings) {
    Text(strings.text(
        "Moerise 项目维护者使用每日汇总比较功能使用次数、等待时间和故障。字段包括客户端和 Core 版本、Android 大版本、操作、结果及耗时档，例如「关键词搜索，成功，1 秒以内」。",
        "Moerise maintainers use daily totals to compare feature use, waits and failures. Fields include client and Core versions, Android API level, operation, result and duration range, such as “keyword search, success, under 1 s”."))
    Text(strings.text(
        "本机汇总最多保留 48 小时，每 24 小时最多经本人 Core 发送一次。项目接收端保留每日汇总 30 天。关闭开关会丢弃未发批次。",
        "This device keeps totals for up to 48 hours and sends at most one batch per 24 hours through your Core. Project daily totals expire after 30 days. Turning sharing off discards unsent counts."))
}

@Composable
fun PrivacySettings(controller: PrivacyController, strings: Strings) {
    val state by controller.state.collectAsState()
    var preview by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    val uri = LocalUriHandler.current
    val haptic = rememberMoeriseHaptic()
    val notice = LocalMobileNotice.current
    fun copy(summary: String) { clipboard.setText(AnnotatedString(summary)); haptic(); notice("COPIED") }
    Column {
        ShareChoice(state.enabled && state.allowed != false, state.allowed != false, strings,
            enabled = !state.choiceSaveFailed, change = { haptic(); controller.choose(it) })
        if (state.choiceSaveFailed) PrivacyChoiceRetry(controller, strings)
        Spacer(Modifier.height(16.dp))
        SettingsBookRow(strings.text("查看诊断摘要", "View diagnostic summary"), "",
            { text = controller.diagnosticSummary(strings); preview = true }, Modifier.testTag("diagnostic_summary"))
        HorizontalDivider(color = MoeriseColors.Line)
        SettingsBookRow(strings.text("反馈问题", "Report an issue"), "",
            { uri.openUri("https://github.com/Fermin214/Moerise/issues") })
    }
    if (preview) PaperPrompt(strings.text("诊断摘要", "Diagnostic summary"), { preview = false }, body = {
            Text(strings.text("反馈问题时可复制以下基础环境信息。", "Copy these basic environment details when reporting an issue."))
            PaperTextField(text, { text = it }, strings.text("诊断摘要", "Diagnostic summary"), "diagnostic_summary_content",
                enabled = true, minLines = 3, showLabel = false)
        }) {
        PaperPromptAction(strings.text("关闭", "Close"), { preview = false })
        PaperPromptAction(strings.text("复制诊断摘要", "Copy diagnostic summary"), { copy(text); preview = false }, primary = true)
    }
}

@Composable
private fun PrivacyChoiceRetry(controller: PrivacyController, strings: Strings) {
    Text(strings.text("未能保存统计设置。", "Could not save statistics settings."), color = MaterialTheme.colorScheme.error)
    TextButton(controller::retryChoice, modifier = Modifier.testTag("privacy_choice_retry")) {
        Text(strings.text("重试", "Retry"))
    }
}
