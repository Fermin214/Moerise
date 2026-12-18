package io.github.fermin214.moerise.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

@Composable
fun SettingsScreen(
    mobile: MobileController,
    strings: Strings,
    onMenu: () -> Unit,
    onSearch: () -> Unit,
    onPairAgain: () -> Unit = {},
) {
    val controller = mobile.settings
    val state by controller.state.collectAsState()
    val language by mobile.session.language.collectAsState()
    val preferencesError by mobile.session.preferencesError.collectAsState()
    val theme by mobile.session.theme.collectAsState()
    val themeError by mobile.session.themeError.collectAsState()
    val sync by mobile.sync.state.collectAsState()
    val connection by mobile.session.state.collectAsState()
    val client = mobile.session.core
    val lists = mobile.settingsLists()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var editor by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    var dataDialog by remember { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()
    val haptic = rememberMoeriseHaptic()
    fun edit(target: String) { controller.discardDraft(); editor = target }
    fun close() {
        if (state.busy) return
        if (controller.dirty()) discard = true else editor = null
    }

    LaunchedEffect(controller, client) { controller.load() }
    LaunchedEffect(controller, tab) {
        controller.selectTab(tab)
        scroll.scrollTo(0)
    }
    LaunchedEffect(lists, tab, connection.connected) {
        if (tab == 0 && connection.connected) lists?.prewarm()
    }
    LaunchedEffect(state.status) {
        if (state.status in setOf("SETTINGS_SAVED", "SETTINGS_UNCHANGED")) editor = null
    }
    val indexStatus = state.models.settingsText("index_status")
    val indexError = state.checkErrors["models"]
    LaunchedEffect(indexStatus, indexError, state.conflict) {
        if (indexStatus in setOf("building", "unavailable") || indexError != null || state.conflict) advanced = true
    }
    DisposableEffect(controller) { onDispose { controller.leave() } }

    Column(Modifier.fillMaxSize().safeDrawingPadding().testTag("settings_page")) {
        WebToolbar(strings, onMenu = onMenu, onSearch = onSearch, title = strings.text("设置", "Settings"))
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).imePadding().testTag("settings_scroll")) {
            Column(
                Modifier.align(Alignment.TopCenter).widthIn(max = 992.dp).fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                WebTabs(
                    listOf(
                        strings.text("通用", "General"),
                        strings.text("回顾与推送", "Review & delivery"),
                        strings.text("隐私", "Privacy"),
                    ),
                    tab, { if (!state.busy) tab = it }, tagPrefix = "settings_tab", enabled = !state.busy,
                )
                Spacer(Modifier.height(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(28.dp)) {
                    if (tab == 0) {
                        val profile = connection.profile
                        val canPair = profile?.lanFingerprint != null
                        val pairingError = canPair && connection.error == "LAN_CONNECTION_FAILED"
                        SettingsSection(strings.text("界面", "Interface")) {
                            SettingsSelect(
                                theme.name,
                                listOf(
                                    UiTheme.SYSTEM.name to strings.text("跟随系统", "Follow system"),
                                    UiTheme.LIGHT.name to strings.text("浅色", "Light"),
                                    UiTheme.DARK.name to strings.text("深色", "Dark"),
                                ),
                                strings.text("外观", "Appearance"), enabled = true, tag = "settings_theme", bookRow = true,
                            ) { mobile.session.theme(UiTheme.valueOf(it)) }
                            if (themeError != null) SettingsMessage(strings.text(
                                "外观设置未能保存，请重新选择。", "Could not save the appearance setting. Select it again."), error = true)
                            HorizontalDivider(color = MoeriseColors.Line)
                            SettingsSelect(
                                language.name,
                                listOf(
                                    UiLanguage.SYSTEM.name to strings.text("跟随系统", "Follow system"),
                                    UiLanguage.CHINESE.name to "简体中文",
                                    UiLanguage.ENGLISH.name to "English",
                                ),
                                strings.text("语言", "Language"), enabled = !state.busy, tag = "settings_language", bookRow = true,
                            ) { mobile.session.language(UiLanguage.valueOf(it)) }
                            if (preferencesError != null) SettingsMessage(strings.text(
                                "语言设置未能保存，请重新选择。", "Could not save the language setting. Select it again."), error = true)
                            if (state.snapshot != null) {
                                HorizontalDivider(color = MoeriseColors.Line)
                                SettingsCheckbox(controller, state, "stargazing.enabled",
                                    strings.text("显示折枝", "Show Bough"), atomic = true)
                            }
                        }
                        SettingsSection(strings.text("数据", "Data")) {
                            SettingsBookRow(strings.text("回收站", "Trash"), "", { dataDialog = "trash" },
                                Modifier.testTag("settings_trash"))
                            HorizontalDivider(color = MoeriseColors.Line)
                            SettingsBookRow(strings.text("导入与导出", "Import and export"), "", { dataDialog = "transfer" },
                                Modifier.testTag("settings_transfer"))
                            if (pairingError) {
                                HorizontalDivider(color = MoeriseColors.Line)
                                SettingsBookRow(strings.text("重新配对电脑", "Pair with a computer again"), profile?.origin.orEmpty(),
                                    onPairAgain, Modifier.testTag("settings_pair_again"))
                                SettingsMessage(connectionError("LAN_CONNECTION_FAILED", strings), error = true)
                            }
                        }
                        SettingsIndexStatus(state, strings)
                        SettingsDisclosure(strings.text("高级设置", "Advanced settings"), advanced, { advanced = !advanced },
                            strings, "settings_advanced") {
                            SettingsBookRow(strings.text("向量模型", "Embedding model"),
                                if (state.values["embedding.enabled"] == "true") state.values["embedding.model"].orEmpty()
                                else strings.text("已关闭", "Disabled"), { edit("embedding") },
                                Modifier.testTag("settings_embedding"), enabled = state.ready && !state.conflict)
                            HorizontalDivider(color = MoeriseColors.Line)
                            SettingsBookRow(strings.text("访问令牌", "Access tokens"), "", { dataDialog = "ai-tokens" },
                                Modifier.testTag("settings_ai_tokens"))
                            HorizontalDivider(color = MoeriseColors.Line)
                            SettingsBookRow(strings.text("AI 修改记录", "AI changes"), "", { dataDialog = "ai-revisions" },
                                Modifier.testTag("settings_ai_revisions"))
                            if (state.snapshot != null) {
                                HorizontalDivider(color = MoeriseColors.Line)
                                SettingsTimezone(controller, state, strings)
                            }
                            HorizontalDivider(color = MoeriseColors.Line)
                            val lastSync = sync.lastSyncAt?.let { displayServiceTime(java.time.Instant.ofEpochMilli(it).toString(),
                                profile?.timezone ?: "UTC") }
                            val syncAction = LocalWebSyncAction.current ?: mobile::synchronize
                            SettingsStatusAction(strings.text("上次同步", "Last sync"), lastSync ?: strings.text("尚未同步", "No sync yet")) {
                                TextButton(syncAction, Modifier.heightIn(min = 44.dp).testTag("settings_sync"),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Muted)) {
                                    Text(strings.text("立即同步", "Sync now"), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            if (canPair && !pairingError) {
                                HorizontalDivider(color = MoeriseColors.Line)
                                SettingsBookRow(strings.text("重新配对电脑", "Pair with a computer again"), profile?.origin.orEmpty(),
                                    onPairAgain, Modifier.testTag("settings_pair_again"))
                            }
                        }
                    }
                    if (tab == 1 && state.snapshot != null) SettingsReview(controller, state, strings, ::edit)
                    if (tab == 2) PrivacySettings(mobile.privacy, strings)
                    if (tab != 2 && editor == null) {
                        val reload = !state.loading && (state.snapshot == null || state.conflict || !state.ready && state.error != null)
                        if (state.loading || state.error != null || reload) Column {
                            if (state.loading) SettingsHint(strings.text("正在加载设置…", "Loading settings…"))
                            state.error?.let { SettingsMessage(settingsMessage(it, strings), error = true) }
                            if (reload) PaperSecondaryButton(strings.text("重新加载设置", "Reload settings"),
                                if (state.snapshot == null) controller::load else controller::reload,
                                modifier = Modifier.testTag("settings_reload"), enabled = !state.busy)
                        }
                    }
                    if (tab == 0) connection.profile?.let { profile ->
                        SettingsSection(strings.text("账号", "Account")) {
                            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 6.dp),
                                verticalArrangement = Arrangement.Center) {
                                Text(profile.displayName.trim().ifBlank { profile.userName.removePrefix("users/") },
                                    style = MaterialTheme.typography.bodyMedium, color = MoeriseColors.Ink)
                                SettingsHint(profile.origin)
                            }
                            HorizontalDivider(color = MoeriseColors.Line)
                            SettingsBookRow(strings.text("修改密码", "Change password"), "", { dataDialog = "password" },
                                Modifier.testTag("settings_password"))
                            HorizontalDivider(color = MoeriseColors.Line)
                            TextButton(mobile::askLogout, Modifier.align(Alignment.End).heightIn(min = 44.dp).testTag("account_logout"),
                                colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Danger), contentPadding = PaddingValues(0.dp)) {
                                Text(strings.text("退出登录", "Sign out"), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
    if (lists != null) dataDialog?.let { target ->
        key(lists, target) {
            LocalDataDialog(target, lists, strings, { mobile.refreshSettingsNotes(lists) }) { dataDialog = null }
        }
    }
    editor?.let { target ->
        val title = when (target) {
            "review" -> strings.text("每日回顾", "Daily review")
            "times" -> strings.text("推送时段", "Delivery times")
            "embedding" -> strings.text("向量模型", "Embedding model")
            else -> channelLabel(target, strings)
        }
        val primarySecret = SettingsForm.channelSecrets[target]
        val check = when {
            target == "embedding" -> state.values["embedding.enabled"] == "true" && state.secrets["embedding_api_key"]?.action != "clear"
            primarySecret != null -> state.secrets[primarySecret]?.action == "replace" ||
                state.secrets[primarySecret]?.action != "clear" &&
                state.snapshot.settingsObject("secrets").settingsObject(primarySecret).settingsBoolean("configured")
            else -> false
        }
        PaperDialog(::close, Modifier.testTag("settings_editor_panel"), windowPadding = 24.dp,
            windowTag = "settings_editor_window") {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(title, style = MaterialTheme.typography.titleLarge, color = MoeriseColors.Ink)
                        Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(paperFormSpacing)) {
                            when (target) {
                                "review" -> SettingsReviewFields(controller, state, strings)
                                "times" -> SettingsTimes(controller, state, strings)
                                "embedding" -> SettingsModel(controller, state, strings)
                                else -> SettingsChannelFields(target, controller, state, strings)
                            }
                            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            state.error?.let { SettingsMessage(settingsMessage(it, strings), error = true) }
                            if (state.conflict || !state.ready && state.error != null) PaperSecondaryButton(strings.text("重新加载设置", "Reload settings"),
                                controller::reload, modifier = Modifier.testTag("settings_reload"), enabled = !state.loading)
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically) {
                            PaperSecondaryButton(strings.text("关闭", "Close"), ::close, enabled = !state.busy)
                            WebAction(if (check) strings.text("测试并保存", "Test and save") else strings.text("保存", "Save"),
                                { haptic(); controller.save(target.takeIf { it == "embedding" || it in SettingsForm.channelSecrets }) },
                                enabled = state.ready && !state.busy && !state.conflict, modifier = Modifier.testTag("settings_save"))
                        }
                    }
        }
    }
    if (discard) PaperPrompt(strings.text("放弃未保存的修改？", "Discard unsaved changes?"), { discard = false }) {
        PaperPromptAction(strings.text("继续编辑", "Keep editing"), { discard = false })
        PaperPromptAction(strings.text("放弃修改", "Discard changes"),
            { controller.discardDraft(); discard = false; editor = null }, danger = true)
    }
}

@Composable
private fun SettingsTimezone(controller: SettingsController, state: SettingsUiState, strings: Strings) {
    val zones = remember { (ZoneId.getAvailableZoneIds() + ZoneId.systemDefault().id + "UTC").sorted() }
    val value = state.atomicValues["timezone"] ?: state.values["timezone"].orEmpty()
    val title = strings.text("时区", "Timezone")
    var choosing by remember { mutableStateOf(false) }
    SettingsBookRow(title, value, { choosing = true }, Modifier.testTag("settings_timezone"), state.ready && !state.busy && !state.conflict)
    if (choosing && state.ready) PaperPrompt(title, { choosing = false }, scrollBody = false, body = {
        LazyColumn(Modifier.heightIn(max = 360.dp), state = rememberLazyListState(zones.indexOf(value).coerceAtLeast(0))) {
            items(zones, key = { it }) { zone ->
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable {
                    choosing = false
                    if (zone != value) controller.saveAtomic("timezone", zone)
                }, verticalAlignment = Alignment.CenterVertically) { Text(zone, color = MoeriseColors.Ink) }
            }
        }
    }) { PaperPromptAction(strings.text("关闭", "Close"), { choosing = false }) }
}

private enum class DeliveryGuidance { ConfigureChannel, ChooseChannel }

@Composable
private fun SettingsReview(controller: SettingsController, state: SettingsUiState, strings: Strings, edit: (String) -> Unit) {
    val configured = SettingsForm.channelSecrets.filterValues { secret ->
        state.snapshot.settingsObject("secrets").settingsObject(secret).settingsBoolean("configured")
    }.keys
    val channels = state.snapshot.settingsObject("channel_status")
    val channelActivity = configured.isNotEmpty() || SettingsForm.channelSecrets.keys.any { kind ->
        val status = channels.settingsObject(kind)
        !status.settingsText("detail").isNullOrBlank() || status.settingsText("state")?.let { it != "disabled" } == true
    }
    var channelsOpen by rememberSaveable { mutableStateOf(channelActivity) }
    var guidance by remember { mutableStateOf<DeliveryGuidance?>(null) }
    val kind = (state.atomicValues["channel.kind"] ?: state.values["channel.kind"]).orEmpty()
    val pushEnabled = (state.atomicValues["notifications.enabled"] ?: state.values["notifications.enabled"]) == "true"
    val editable = state.ready && !state.conflict
    val haptic = rememberMoeriseHaptic()
    LaunchedEffect(channelActivity) { if (channelActivity) channelsOpen = true }
    LaunchedEffect(configured) {
        if (configured.isNotEmpty() && guidance == DeliveryGuidance.ConfigureChannel) guidance = null
    }

    SettingsSection(strings.text("每日回顾", "Daily review")) {
        val count = state.values["review.count"].orEmpty()
        SettingsBookRow(strings.text("回顾规则", "Review rules"), strings.text("$count 条", "$count notes"),
            { edit("review") }, enabled = editable)
        HorizontalDivider(color = MoeriseColors.Line)
        val pushLabel = strings.text("开启回顾推送", "Enable review delivery")
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(pushLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MoeriseColors.Ink)
            PaperSwitch(pushEnabled, pushLabel, Modifier.testTag("settings_notifications_enabled"), enabled = editable) { checked ->
                haptic()
                val destination = kind.takeIf { it in configured } ?: configured.singleOrNull()
                guidance = null
                when {
                    !checked -> controller.saveAtomic("notifications.enabled", "false")
                    destination == kind -> controller.saveAtomic("notifications.enabled", "true")
                    destination != null -> controller.saveAtomic("channel.kind" to destination, "notifications.enabled" to "true")
                    configured.isEmpty() -> {
                        guidance = DeliveryGuidance.ConfigureChannel
                        channelsOpen = true
                    }
                    else -> guidance = DeliveryGuidance.ChooseChannel
                }
            }
        }
        when (guidance) {
            DeliveryGuidance.ConfigureChannel -> SettingsHint(strings.text("请先配置任一消息渠道", "Configure a messaging channel first"))
            DeliveryGuidance.ChooseChannel -> SettingsHint(strings.text("请先选择发往渠道", "Choose a delivery channel first"))
            null -> Unit
        }
        if (configured.isNotEmpty() || pushEnabled) {
            HorizontalDivider(color = MoeriseColors.Line)
            SettingsSelect(kind, channelChoices(strings).filter { (value, _) -> value == "none" || value == kind || value in configured },
                strings.text("定时回顾发往", "Send scheduled reviews to"),
                enabled = editable, tag = "settings_channel_kind", bookRow = true) {
                haptic()
                val enable = guidance == DeliveryGuidance.ChooseChannel && it in configured
                guidance = null
                if (enable) controller.saveAtomic("channel.kind" to it, "notifications.enabled" to "true")
                else controller.saveAtomic("channel.kind", it)
            }
            val target = when (kind) {
                "telegram" -> state.values["channel.destination"]
                "feishu-app" -> state.values["channel.user_open_id"]
                else -> null
            }?.takeIf { it.isNotBlank() } ?: channels.settingsObject(kind).settingsText("peer")
            if (kind != "none") {
                if (!target.isNullOrBlank()) SettingsHint(strings.text("接收会话：$target", "Receiving chat: $target"))
                else if (kind != "feishu-webhook") SettingsHint(strings.text("等待建立私聊", "Waiting for a private chat"))
            }
            HorizontalDivider(color = MoeriseColors.Line)
            SettingsBookRow(strings.text("推送时段", "Delivery times"), state.times.joinToString(strings.text("、", ", ")),
                { edit("times") }, enabled = editable)
        }
    }
    Column {
        SettingsDisclosure(strings.text("消息渠道", "Messaging channels"), channelsOpen, { channelsOpen = !channelsOpen },
            strings, "settings_channels") {
            SettingsChannels(state, strings, edit)
        }
        if ("channels" in state.checkErrors) SettingsMessage(strings.text("连接状态不可用", "Connection status unavailable"), error = true)
    }
    if (!state.deliveries.isNullOrEmpty() || pushEnabled || "history" in state.checkErrors) SettingsHistory(controller, state, strings)
}

@Composable
private fun SettingsReviewFields(controller: SettingsController, state: SettingsUiState, strings: Strings) {
        SettingsField(
            controller, state, "review.count", strings.text("每次数量（条）", "Notes per review"),
            keyboard = KeyboardType.Number,
        )
        SettingsField(
            controller, state, "review.min_age_hours", strings.text("等待期（小时）", "Minimum note age (hours)"),
            keyboard = KeyboardType.Number,
        )
        SettingsField(
            controller, state, "review.recent_days", strings.text("重复排除期（天）", "Avoid repeats for (days)"),
            keyboard = KeyboardType.Number,
        )
        SettingsCheckbox(controller, state, "review.include_archived", strings.text("包含归档笔记", "Include archived notes"))
}

@Composable
private fun SettingsTimes(controller: SettingsController, state: SettingsUiState, strings: Strings) {
        Column(verticalArrangement = Arrangement.spacedBy(paperFormSpacing)) {
            state.times.forEachIndexed { index, value ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PaperTextField(
                        value,
                        { controller.changeTime(index, it) },
                        strings.text("推送时段 ${index + 1}", "Delivery time ${index + 1}"),
                        tag = "settings_time_$index",
                        enabled = state.ready && !state.busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                        modifier = Modifier.weight(1f),
                    )
                    SettingsGhost(
                        strings.text("移除", "Remove"),
                        { controller.removeTime(index) },
                        enabled = state.ready && !state.busy && state.times.size > 1,
                        modifier = Modifier.testTag("settings_time_remove_$index"),
                    )
                }
            }
            SettingsGhost(
                strings.text("添加时段", "Add time"),
                controller::addTime,
                enabled = state.ready && !state.busy && state.times.size < 24,
                modifier = Modifier.testTag("settings_time_add"),
            )
            SettingsHint(strings.text(
                "时段数即每日推送次数；每个时段分配不同笔记。",
                "Each time schedules one daily delivery with a different set of notes.",
            ))
        }
}

@Composable
internal fun SettingsIndexStatus(state: SettingsUiState, strings: Strings) {
        val models = state.models
        val building = models.settingsObject("vector_index").settingsObject("building")
        val indexState = models.settingsText("index_status")
        val pollError = state.checkErrors["models"]
        val showProgress = !state.conflict && pollError == null && building != null && indexState in setOf("building", "unavailable")
        val completed = building.settingsText("completed_chunks")?.toLongOrNull() ?: 0L
        val total = building.settingsText("chunks")?.toLongOrNull() ?: 0L
        val label = when {
            state.conflict -> strings.text("索引状态已失效，请重新加载设置。", "Index status is out of date. Reload Settings.")
            pollError != null -> settingsMessage(pollError, strings)
            indexState == null || indexState == "ready" || indexState == "disabled" -> null
            indexState == "waiting" -> strings.text("语义索引等待同步或构建", "Semantic index waiting for sync or build")
            indexState == "building" -> strings.text("语义索引构建中", "Building semantic index")
            indexState == "unavailable" -> strings.text("语义索引构建失败，等待重试", "Semantic index build failed; waiting to retry")
            else -> strings.text("索引状态不可用", "Index status unavailable")
        }
        val progressText = if (showProgress) strings.text(
            "，$completed/$total 个片段",
            "，$completed/$total ${if (total == 1L) "chunk" else "chunks"}",
        ) + building.settingsText("last_error")?.takeIf { it.isNotBlank() }?.let { "，$it" }.orEmpty() else ""
        if (label != null) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SettingsMessage(label + progressText, error = pollError != null && !state.conflict)
            if (showProgress) LinearProgressIndicator(
                progress = { (completed.toFloat() / total.coerceAtLeast(1L)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = strings.text("语义索引进度", "Semantic index progress")
                },
            )
        }
}

@Composable
private fun SettingsModel(
    controller: SettingsController,
    state: SettingsUiState,
    strings: Strings,
) {
    var advanced by remember { mutableStateOf(false) }
    DisposableEffect(controller) { onDispose { controller.cancelCheck("embedding") } }
    LaunchedEffect(state.error) { if (state.error != null && !state.conflict && state.error != "SETTINGS_SECRET_INVALID") advanced = true }
    SettingsCheckbox(controller, state, "embedding.enabled", strings.text("启用 Embedding", "Enable embeddings"))
    SettingsChoiceField(
        controller, state, "embedding.protocol", strings.text("接口协议", "API protocol"),
        listOf("dashscope" to "DashScope",
            "openai-compatible" to strings.text("OpenAI 兼容 Embedding", "OpenAI compatible embeddings")),
    )
    SettingsField(controller, state, "embedding.base_url", strings.text("API 地址", "API URL"), keyboard = KeyboardType.Uri)
    SettingsField(controller, state, "embedding.model", strings.text("模型名称", "Model name"))
    SettingsSecret(controller, state, strings, "embedding_api_key", "Embedding API Key")
    if (state.snapshot.settingsObject("settings").settingsObject("embedding").settingsBoolean("enabled") && !controller.dirty()) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SettingsGhost(strings.text("检查 Embedding 连接", "Check Embedding connection"),
                { controller.checkModel("embedding") }, Modifier.testTag("settings_embedding_check"),
                enabled = controller.canCheckModel("embedding"), flush = true)
            val failure = state.checkErrors["embedding"]
            val duration = state.checks["embedding"].settingsText("duration_ms")
            when {
                state.checking.contains("embedding") -> LinearProgressIndicator(Modifier.fillMaxWidth())
                failure != null -> SettingsMessage(settingsMessage(failure, strings), error = true,
                    modifier = Modifier.testTag("settings_embedding_check_result"))
                duration != null -> SettingsMessage(strings.text("连接正常（$duration ms）", "Connection successful ($duration ms)"),
                    modifier = Modifier.testTag("settings_embedding_check_result"))
            }
        }
    }
    TextButton({ advanced = !advanced }, Modifier.fillMaxWidth().testTag("settings_embedding_advanced").semantics {
        stateDescription = if (advanced) strings.text("已展开", "Expanded") else strings.text("已收起", "Closed")
    }, contentPadding = PaddingValues(0.dp), colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Ink)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(strings.text("高级参数", "Advanced settings"), Modifier.weight(1f))
            WebIcon(WebIcon.ChevronRight, modifier = Modifier.size(16.dp).rotate(if (advanced) -90f else 90f)
                .testTag("settings_embedding_advanced_arrow"))
        }
    }
    if (!advanced) return
    SettingsField(
        controller, state, "embedding.timeout_seconds", strings.text("请求超时（秒）", "Request timeout (seconds)"),
        keyboard = KeyboardType.Decimal,
    )
    SettingsField(
        controller, state, "embedding.max_concurrency", strings.text("并发数", "Concurrency"),
        keyboard = KeyboardType.Number,
    )
    SettingsField(
        controller, state, "embedding.max_retries", strings.text("重试次数", "Retries"),
        keyboard = KeyboardType.Number,
    )
    val generic = state.values["embedding.protocol"] == "openai-compatible"
    SettingsField(
        controller, state, "embedding.dimensions", strings.text("向量维度", "Vector dimensions"),
        keyboard = KeyboardType.Number,
    )
    if (generic) SettingsCheckbox(
        controller, state, "embedding.send_dimensions", strings.text("发送维度参数", "Send dimensions parameter"),
        hint = strings.text(
            "让模型按你填写的维度生成向量。模型只支持固定维度时可以关闭。",
            "Ask the model to generate vectors at your chosen size. Leave this off for a fixed-size model.",
        ),
    )
    SettingsField(
        controller, state, "embedding.batch_size", strings.text("批量大小", "Batch size"),
        keyboard = KeyboardType.Number,
    )
    if (!generic) SettingsField(
        controller, state, "embedding.query_instruction", strings.text("查询指令", "Query instruction"),
        multiline = true,
        hint = strings.text("在搜索词前加一句任务提示，帮助模型理解你想找什么。",
            "Add a short instruction before the search text to tell the model what to look for."),
    )
}

private fun channelChoices(strings: Strings) = listOf(
    "none" to strings.text("不推送", "No destination"),
    "qq" to strings.text("QQ 私聊", "QQ private chat"),
    "telegram" to "Telegram",
    "feishu-app" to strings.text("飞书应用机器人", "Feishu app bot"),
    "feishu-webhook" to strings.text("飞书群 Webhook", "Feishu group webhook"),
)

private fun channelLabel(value: String?, strings: Strings): String = channelChoices(strings)
    .firstOrNull { it.first == value }?.second ?: when (value) {
    "disabled" -> strings.text("未配置", "Not configured")
    "configured" -> strings.text("已配置", "Configured")
    "connecting" -> strings.text("连接中", "Connecting")
    "awaiting_verification" -> strings.text("等待回调验证", "Waiting for callback verification")
    "connected" -> strings.text("已连接", "Connected")
    "disconnected" -> strings.text("连接已断开", "Disconnected")
    "error" -> strings.text("连接失败", "Connection failed")
    "BOT_CREDENTIALS" -> strings.text("请检查机器人凭据。", "Check the bot credentials.")
    "BOT_CONNECTION" -> strings.text("网络连接中断。", "Network connection interrupted.")
    "QQ_SESSION_LOST" -> strings.text("离线期间可能有消息未收到。", "Messages may have been missed while offline.")
    "BOT_RATE_LIMITED" -> strings.text("平台限制了请求频率。", "The platform is rate limiting requests.")
    "BOT_PROTOCOL" -> strings.text("平台响应异常。", "Unexpected platform response.")
    "TELEGRAM_WEBHOOK" -> strings.text("外部 Webhook 已占用收件。", "An external webhook is receiving updates.")
    "BOT_STORAGE" -> strings.text("收件记录写入失败。", "Could not save incoming messages.")
    "STATE_KEY_REQUIRED" -> strings.text("请配置状态加密密钥。", "Configure the state encryption key.")
    "FEISHU_CONNECTION_ERROR" -> strings.text("连接飞书失败。", "Could not connect to Feishu.")
    "pending" -> strings.text("等待发送", "Queued")
    "running" -> strings.text("发送中", "Sending")
    "sent" -> strings.text("已发送", "Sent")
    "failed" -> strings.text("发送失败", "Delivery failed")
    else -> value.orEmpty()
}

@Composable
private fun SettingsChannels(state: SettingsUiState, strings: Strings, edit: (String) -> Unit) {
    val channels = state.snapshot.settingsObject("channel_status")
    val uri = LocalUriHandler.current
    SettingsForm.channelSecrets.entries.forEachIndexed { index, (kind, secret) ->
        if (index > 0) HorizontalDivider(color = MoeriseColors.Line)
        val status = channels.settingsObject(kind)
        val configured = state.snapshot.settingsObject("secrets").settingsObject(secret).settingsBoolean("configured")
        val detail = listOf(channelLabel(status.settingsText("state") ?: if (configured) "configured" else "disabled", strings),
            channelLabel(status.settingsText("detail"), strings), status.settingsText("peer").orEmpty())
            .filter { it.isNotBlank() }.joinToString(strings.text("、", ", "))
        SettingsBookRow(channelLabel(kind, strings), detail, { edit(kind) }, enabled = state.ready && !state.conflict)
        if (kind == "telegram") {
            val link = status.settingsText("link").orEmpty()
            if (state.ready && Regex("https://t\\.me/[A-Za-z0-9_]+(?:\\?start=[A-Za-z0-9_-]{1,64})?").matches(link)) {
                SettingsGhost(strings.text("打开机器人", "Open bot"), { runCatching { uri.openUri(link) } },
                    modifier = Modifier.testTag("settings_open_telegram"))
            }
        }
    }
}

@Composable
private fun SettingsChannelFields(target: String, controller: SettingsController, state: SettingsUiState, strings: Strings) {
    when (target) {
        "qq" -> {
            SettingsField(controller, state, "channel.qq_app_id", "QQ AppID", keyboard = KeyboardType.Ascii)
            SettingsSecret(controller, state, strings, "qq_app_secret", "QQ AppSecret")
        }
        "telegram" -> {
            SettingsSecret(controller, state, strings, "bot_token", "Telegram Bot Token")
            SettingsField(controller, state, "channel.destination", strings.text("Telegram 接收会话", "Telegram delivery chat"),
                hint = strings.text("留空使用本人私聊，也可填写群或频道的 Chat ID。", "Leave blank for your private chat, or enter a group or channel Chat ID."),
                keyboard = KeyboardType.Ascii)
        }
        "feishu-app" -> {
        SettingsChoiceField(controller, state, "channel.feishu_mode", strings.text("接收方式", "Receive messages via"),
            listOf("websocket" to strings.text("长连接", "WebSocket"), "callback" to strings.text("公网回调", "Public callback")))
        SettingsField(controller, state, "channel.app_id", "App ID")
        SettingsSecret(controller, state, strings, "app_secret", "App Secret")
        SettingsField(controller, state, "channel.user_open_id", strings.text("用户 Open ID", "User Open ID"),
            hint = strings.text("私人应用可留空以绑定首个私聊。多人应用请指定用户。", "Leave blank to bind the first private chat. Specify a user for shared apps."))
        if (state.values["channel.feishu_mode"] == "callback") {
            SettingsSecret(controller, state, strings, "verification_token", "Verification Token")
            SettingsSecret(controller, state, strings, "encrypt_key", "Encrypt Key")
        }
        }
        "feishu-webhook" -> {
        SettingsSecret(controller, state, strings, "webhook_url", "Webhook URL")
        SettingsSecret(controller, state, strings, "webhook_secret", "Webhook Secret")
        SettingsCheckbox(controller, state, "channel.webhook_images", strings.text("推送图片", "Include images"))
        val images = state.values["channel.webhook_images"] == "true"
        if (images) SettingsField(controller, state, "channel.webhook_app_id", "Webhook App ID")
        if (images || state.snapshot.settingsObject("secrets").settingsObject("webhook_app_secret").settingsBoolean("configured")) {
            SettingsSecret(controller, state, strings, "webhook_app_secret", "Webhook App Secret", allowReplace = images)
        }
        }
    }
}

@Composable
private fun SettingsHistory(controller: SettingsController, state: SettingsUiState, strings: Strings) {
    SettingsSection(strings.text("最近发送记录", "Recent deliveries")) {
        val items = state.deliveries
        if ("history" in state.checkErrors) SettingsMessage(strings.text("读取发送记录失败。", "Could not load delivery history."), error = true)
        else if (items == null) SettingsHint(strings.text("加载中…", "Loading…"))
        else if (items.isEmpty()) SettingsHint(strings.text("暂无发送记录", "No deliveries yet"))
        items.orEmpty().forEachIndexed { index, item ->
            if (index > 0) HorizontalDivider(color = MoeriseColors.Line)
            val kind = channelChoices(strings).firstOrNull { it.first == item.settingsText("channel_kind") }?.second
            val status = item.settingsText("status")
            val id = item.settingsText("id").orEmpty()
            SettingsHint(listOfNotNull(item.settingsText("date"), item.settingsText("clock"), kind,
                channelLabel(status, strings), item.settingsText("last_error")).filter { it.isNotBlank() }.joinToString(strings.text("、", ", ")))
            if (status == "failed" && id.isNotEmpty()) key(id) {
                TextButton({ controller.retryDelivery(id) }, enabled = state.ready && id !in state.resending && !state.busy) {
                    Text(strings.text("重试", "Retry"))
                }
            }
        }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MoeriseColors.Ink,
            modifier = Modifier.padding(bottom = 4.dp).semantics { heading() })
        content()
    }
}

@Composable
private fun SettingsDisclosure(
    title: String, expanded: Boolean, toggle: () -> Unit, strings: Strings, tag: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(role = Role.Button, onClick = toggle)
            .testTag(tag).semantics {
                heading()
                stateDescription = if (expanded) strings.text("已展开", "Expanded") else strings.text("已收起", "Closed")
            }, verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MoeriseColors.Ink)
            WebIcon(WebIcon.ChevronRight, modifier = Modifier.size(16.dp).rotate(if (expanded) -90f else 90f),
                tint = MoeriseColors.Muted)
        }
        if (expanded) {
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}

@Composable
internal fun SettingsBookRow(label: String, value: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    BoxWithConstraints(modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(vertical = 8.dp),
        contentAlignment = Alignment.CenterStart) {
        val labelLimit = maxWidth * .5f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, if (value.isEmpty()) Modifier.weight(1f) else Modifier.widthIn(max = labelLimit),
                style = MaterialTheme.typography.bodyMedium, color = MoeriseColors.Ink)
            if (value.isNotEmpty()) Text(value, Modifier.weight(1f).testTag("settings_book_value"), style = MaterialTheme.typography.bodySmall,
                color = MoeriseColors.Muted, textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
            WebIcon(WebIcon.ChevronRight, modifier = Modifier.size(14.dp).testTag("settings_book_chevron"), tint = MoeriseColors.Muted)
        }
    }
}

@Composable
private fun SettingsStatusAction(label: String, status: String, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MoeriseColors.Ink)
            SettingsHint(status)
        }
        action()
    }
}

@Composable
private fun SettingsField(
    controller: SettingsController,
    state: SettingsUiState,
    path: String,
    label: String,
    hint: String = "",
    keyboard: KeyboardType = KeyboardType.Text,
    multiline: Boolean = false,
    minLines: Int = if (multiline) 3 else 1,
    enabled: Boolean = true,
) {
    PaperTextField(state.values[path].orEmpty(), { controller.change(path, it) }, label,
        tag = "settings_${path.replace('.', '_')}", enabled = enabled && state.ready && !state.busy, hint = hint,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false), minLines = minLines)
}

@Composable
private fun SettingsChoiceField(
    controller: SettingsController,
    state: SettingsUiState,
    path: String,
    label: String,
    choices: List<Pair<String, String>>,
) {
    val value = state.values[path].orEmpty()
    val options = if (choices.none { it.first == value }) {
        choices + (value to value.ifEmpty { "—" })
    } else choices
    SettingsSelect(value, options, label, enabled = state.ready && !state.busy,
        tag = "settings_${path.replace('.', '_')}") { controller.change(path, it) }
}

@Composable
private fun SettingsCheckbox(
    controller: SettingsController,
    state: SettingsUiState,
    path: String,
    label: String,
    hint: String = "",
    atomic: Boolean = false,
) {
    val haptic = rememberMoeriseHaptic()
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MoeriseColors.Ink)
            if (hint.isNotBlank()) SettingsHint(hint)
        }
        PaperSwitch(checked = (if (atomic) state.atomicValues[path] ?: state.values[path] else state.values[path]) == "true", label = label,
            modifier = Modifier.testTag("settings_${path.replace('.', '_')}"),
            enabled = state.ready && (if (atomic) !state.conflict else !state.busy)) {
            haptic()
            if (atomic) controller.saveAtomic(path, it.toString()) else controller.change(path, it.toString())
        }
    }
}

@Composable
private fun SettingsSecret(
    controller: SettingsController,
    state: SettingsUiState,
    strings: Strings,
    name: String,
    label: String,
    allowReplace: Boolean = true,
) {
    val edit = state.secrets[name]
    val clearing = edit?.action == "clear"
    val configured = state.snapshot.settingsObject("secrets").settingsObject(name).settingsBoolean("configured")
    val inputLabel = if (name == "embedding_api_key") "API Key" else label
    PaperPasswordField(edit?.value.orEmpty(), { controller.secret(name, if (it.isEmpty()) "keep" else "replace", it) },
        label, "settings_secret_${name}_value", enabled = state.ready && !state.busy && !clearing && allowReplace,
        strings = strings, onlyWhenFilled = true,
        placeholder = when {
            clearing -> strings.text("保存后将清除", "Clears on save")
            configured -> strings.text("已保存，留空保持不变", "Saved · leave blank to keep")
            else -> strings.text("输入 $inputLabel", "Enter $inputLabel")
        }, trailing = if (configured || clearing) {
            {
                SettingsGhost(if (clearing) strings.text("恢复", "Restore") else strings.text("清除", "Clear"),
                    { controller.secret(name, if (clearing) "keep" else "clear") },
                    Modifier.widthIn(min = 44.dp).testTag("settings_secret_${name}_clear"), enabled = state.ready && !state.busy, flush = true)
            }
        } else null)
}

@Composable
private fun SettingsSelect(
    value: String,
    options: List<Pair<String, String>>,
    label: String,
    enabled: Boolean,
    tag: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    bookRow: Boolean = false,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    Box(modifier) {
        if (bookRow) {
            SettingsBookRow(
                label, options.firstOrNull { it.first == value }?.second ?: value,
                { expanded = true }, Modifier.testTag(tag), enabled,
            )
        } else {
            Box(
                modifier = Modifier.fillMaxWidth().testTag(tag)
                    .onFocusChanged { focused = it.hasFocus }
                    .paperFieldUnderline(focused || expanded)
                    .semantics { contentDescription = label }
                    .clickable(enabled = enabled, role = Role.Button) { expanded = true },
            ) {
                val ink = MoeriseColors.Ink.copy(alpha = if (enabled) 1f else .5f)
                PaperFormField(label, tag, trailing = { WebIcon(WebIcon.ChevronRight, modifier = Modifier.size(16.dp), tint = ink) }) {
                    Text(options.firstOrNull { it.first == value }?.second ?: value,
                        style = MaterialTheme.typography.bodyLarge, color = ink)
                }
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
            modifier = Modifier.platformTestTags()) {
            options.forEach { (choice, title) ->
                DropdownMenuItem(
                    text = { Text(title, style = MaterialTheme.typography.bodyLarge) },
                    modifier = Modifier.semantics { selected = choice == value },
                    enabled = enabled,
                    onClick = { expanded = false; onSelect(choice) },
                )
            }
        }
    }
}

@Composable
private fun SettingsGhost(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    flush: Boolean = false,
) {
    TextButton(onClick, modifier.heightIn(min = 44.dp), enabled = enabled,
        contentPadding = if (flush) PaddingValues(0.dp) else ButtonDefaults.TextButtonContentPadding,
        colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.Ink)) { Text(label) }
}

@Composable
private fun SettingsHint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, color = MoeriseColors.Muted,
        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
}

@Composable
private fun SettingsMessage(text: String, error: Boolean = false, modifier: Modifier = Modifier) {
    Text(
        text, color = if (error) MaterialTheme.colorScheme.error else MoeriseColors.Muted,
        style = MaterialTheme.typography.bodySmall,
        modifier = modifier.semantics {
            liveRegion = if (error) LiveRegionMode.Assertive else LiveRegionMode.Polite
        },
    )
}

private fun JsonObject?.settingsObject(key: String): JsonObject? = this?.get(key) as? JsonObject
private fun JsonObject?.settingsText(key: String): String? = (this?.get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject?.settingsBoolean(key: String): Boolean = (this?.get(key) as? JsonPrimitive)?.booleanOrNull == true

internal fun settingsMessage(code: String, strings: Strings): String = when (code) {
    "SETTINGS_CONFLICT" -> strings.text(
        "设置已在其他页面更新。重新加载后再编辑。",
        "Settings changed in another page. Reload to continue editing.",
    )
    "SETTINGS_BUSY" ->
        strings.text("设置服务繁忙，请稍后重新保存。", "The settings service is busy. Please save again later.")
    "FEISHU_CALLBACK_CLEAR_REQUIRES_APP_SECRET" ->
        strings.text("清空飞书回调令牌前，请明确选择清空 App Secret，以停用飞书应用机器人。",
            "To clear the Feishu verification token, explicitly choose to clear the App Secret and disable the bot.")
    "INVALID_ARGUMENT", "SETTINGS_INPUT_INVALID" ->
        strings.text("设置不合法，请检查字段、时段和密钥配置。", "Check your settings, delivery times and secrets.")
    "SETTINGS_SECRET_INVALID" -> strings.text("请直接粘贴完整密钥。", "Paste the full credential.")
    "SETTINGS_RESPONSE_INVALID" ->
        strings.text("服务返回的设置不完整，请重新加载。", "The server returned incomplete settings. Reload settings.")
    "SETTINGS_SAVED" -> strings.text("设置已保存。", "Settings saved.")
    "SETTINGS_SAVED_TOMORROW" -> strings.text("已保存，次日生效。", "Saved. Takes effect tomorrow.")
    "SETTINGS_PUSH_STOPPED" -> strings.text("已保存，回顾推送已关闭。", "Saved. Review delivery is off.")
    "EMBEDDING_KEY_ORIGIN" -> strings.text("API 地址更换了域名、协议或端口，请替换或清空密钥。",
        "Replace or clear the key when the API server’s host, scheme or port changes.")
    "SETTINGS_UNCHANGED" ->
        strings.text("没有需要保存的修改。", "No changes to save.")
    "EMBEDDING_DISABLED" ->
        strings.text("请先启用并保存 Embedding。", "Enable embeddings and save your settings first.")
    "EMBEDDING_AUTH" -> strings.text("Embedding 密钥被拒绝，请检查密钥和模型权限。", "The embedding API key was rejected. Check the key and model permissions.")
    "EMBEDDING_REJECTED" -> strings.text("Embedding 请求被拒绝，请检查协议、地址、模型和维度。", "The embedding request was rejected. Check the protocol, URL, model and dimensions.")
    "EMBEDDING_PROTOCOL" -> strings.text("Embedding 返回格式或维度不符合配置。", "The embedding response format or dimensions do not match your settings.")
    "EMBEDDING_RATE_LIMITED" -> strings.text("Embedding 调用受限，请稍后重试。", "Embedding requests are rate limited. Please try again later.")
    "EMBEDDING_UNAVAILABLE" -> strings.text("Embedding 连接失败，请检查服务和地址。", "Could not connect to the embedding service. Check the service and URL.")
    "MODEL_CHECK_TIMEOUT", "CHANNEL_CHECK_TIMEOUT" -> strings.text("连接检查超时，请稍后重试。", "The connection check timed out. Please try again later.")
    "BOT_CREDENTIALS", "BOT_CONNECTION", "BOT_RATE_LIMITED", "BOT_PROTOCOL" -> channelLabel(code, strings)
    "CHANNEL_AUTH" -> strings.text("飞书拒绝了应用凭据，请检查 App ID 和 App Secret。",
        "Feishu rejected the credentials. Check the App ID and App Secret.")
    "UPSTREAM_AUTH_UNAVAILABLE", "UPSTREAM_UNAVAILABLE" ->
        strings.text("Memos 连接失败，请恢复笔记服务后重试。", "Could not connect to Memos. Restore the note service and try again.")
    else -> connectionError(code, strings)
}
