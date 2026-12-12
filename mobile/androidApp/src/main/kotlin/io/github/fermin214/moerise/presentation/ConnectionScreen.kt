package io.github.fermin214.moerise.presentation

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.fermin214.moerise.data.LanPairingLink

@Composable
fun ConnectionScreen(controller: SessionController, strings: Strings, onConnected: () -> Unit = {}) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val state by controller.state.collectAsState()
    val language by controller.language.collectAsState()
    var origin by rememberSaveable(state.profile?.origin) { mutableStateOf(state.profile?.origin ?: "") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var setupToken by remember(origin) { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }
    val paired = state.profile?.lanFingerprint != null
    var connectComputer by rememberSaveable(paired) { mutableStateOf(paired) }
    var errorOnComputer by remember(paired) { mutableStateOf(paired) }
    var changingServer by remember(state.profile?.origin) { mutableStateOf(state.profile == null || paired) }
    var languageMenu by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var pasting by remember { mutableStateOf(false) }
    var cameraUnavailable by remember { mutableStateOf(false) }
    var replacement by remember { mutableStateOf<LanPairingLink?>(null) }
    var invalidLink by remember { mutableStateOf(false) }
    fun paste(unavailable: Boolean = false) {
        scanning = false
        cameraUnavailable = unavailable
        pasting = true
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanning = true else paste(true)
    }
    fun scan() {
        focusManager.clearFocus()
        keyboard?.hide()
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA)) paste(true)
        else if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            scanning = true
        else permission.launch(Manifest.permission.CAMERA)
    }
    fun pair(link: LanPairingLink, replace: Boolean = false) {
        submitted = true
        invalidLink = false
        errorOnComputer = true
        controller.pair(link, replace)
    }
    fun acceptLink(raw: String) {
        scanning = false
        pasting = false
        val link = runCatching { LanPairingLink.parse(raw) }.getOrElse { invalidLink = true; return }
        val existing = state.profile?.lanFingerprint
        if (existing != null && existing != link.fingerprint) replacement = link else pair(link)
    }
    val setup = state.setupOrigin == origin
    val canLogin = !state.busy && origin.isNotBlank() && username.isNotBlank() && password.isNotBlank() &&
        (!setup || setupToken.isNotBlank())
    fun submitLogin() {
        if (canLogin) {
            focusManager.clearFocus()
            keyboard?.hide()
            submitted = true
            errorOnComputer = false
            controller.login(origin, username.trim(), password, setupToken)
        }
    }
    LaunchedEffect(state.connected, state.busy, state.error) {
        if (submitted && !state.busy) {
            submitted = false
            if (state.connected) {
                password = ""
                setupToken = ""
                onConnected()
            }
        }
    }
    DisposableEffect(Unit) { onDispose { password = "" } }
    BoxWithConstraints(Modifier.fillMaxSize().background(MoeriseColors.ScrollPaper).safeDrawingPadding().imePadding()) {
        val fieldSpace = maxHeight
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = fieldSpace)
            .padding(horizontal = 16.dp, vertical = 56.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 360.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                MoeriseBrandMark(modifier = Modifier.testTag("login_brand_mark"))
                Text(if (connectComputer) strings.text("连接电脑", "Connect computer") else "Moerise", modifier = Modifier.padding(start = 1.6.dp, top = 12.dp), fontFamily = FontFamily.Serif,
                    fontSize = 23.sp, letterSpacing = 1.6.sp, color = MoeriseColors.BrandInk)
                Spacer(Modifier.height(36.dp))
                if (!connectComputer) Column(verticalArrangement = Arrangement.spacedBy(paperFormSpacing)) {
                    if (changingServer) PaperTextField(
                        origin, { origin = it }, strings.text("服务地址", "Server address"),
                        "server_origin", !state.busy, placeholder = "https://notes.example.org",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    ) else TextButton(onClick = { changingServer = true }, enabled = !state.busy, modifier = Modifier.testTag("server_change")) {
                        Text(strings.text("更换服务器", "Change server"))
                    }
                    if (setup) PaperPasswordField(
                        setupToken, { setupToken = it }, strings.text("认领令牌", "Setup token"),
                        "server_setup_token", !state.busy, strings,
                    )
                    PaperTextField(
                        username, { username = it }, strings.text("用户名", "Username"),
                        "server_username", !state.busy,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None),
                    )
                    PaperPasswordField(
                        password, { password = it }, strings.text("密码", "Password"),
                        "server_password", !state.busy, strings,
                        visibilityTag = "toggle_password", onSubmit = ::submitLogin,
                    )
                }
                if (!connectComputer) Spacer(Modifier.height(28.dp))
                (if (connectComputer && invalidLink) "INVALID_PAIRING_LINK"
                    else state.error.takeIf { errorOnComputer == connectComputer })?.let {
                    Text(connectionError(it, strings), Modifier.align(Alignment.Start).padding(bottom = 8.dp),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                if (!connectComputer) WebAction(
                    when {
                        state.busy -> strings.text("连接中…", "Connecting…")
                        setup -> strings.text("认领实例", "Claim instance")
                        else -> strings.text("登录", "Sign in")
                    },
                    onClick = ::submitLogin,
                    enabled = canLogin,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("server_login"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                )
                else {
                    WebAction(
                        if (state.busy) strings.text("连接中…", "Connecting…")
                        else strings.text("扫码连接电脑", "Scan to connect to a computer"),
                        onClick = ::scan,
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("scan_to_pair"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { paste() }, enabled = !state.busy, modifier = Modifier.testTag("paste_to_pair"),
                        colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.InkColophon)) {
                        Text(strings.text("粘贴配对链接", "Paste pairing link"))
                    }
                }
            }
        }
        TextButton(onClick = {
            focusManager.clearFocus()
            keyboard?.hide()
            connectComputer = !connectComputer
        }, enabled = !state.busy, modifier = Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = 4.dp)
            .testTag("connection_mode"), colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.InkColophon)) {
            Text(if (connectComputer) strings.text("连接服务器", "Connect server") else strings.text("连接电脑", "Connect computer"))
        }
        Box(Modifier.align(Alignment.TopEnd).padding(end = 12.dp, top = 4.dp)) {
            TextButton(onClick = { languageMenu = true }, enabled = !state.busy, modifier = Modifier.testTag("login_language"),
                colors = ButtonDefaults.textButtonColors(contentColor = MoeriseColors.InkColophon)) {
                Text(when (language) {
                    UiLanguage.SYSTEM -> strings.text("跟随系统", "System")
                    UiLanguage.CHINESE -> "简体中文"
                    UiLanguage.ENGLISH -> "English"
                })
            }
            DropdownMenu(languageMenu, onDismissRequest = { languageMenu = false }, modifier = Modifier.platformTestTags()) {
                UiLanguage.entries.forEach { choice -> DropdownMenuItem(text = { Text(when (choice) {
                    UiLanguage.SYSTEM -> strings.text("跟随系统", "System")
                    UiLanguage.CHINESE -> "简体中文"
                    UiLanguage.ENGLISH -> "English"
                }) }, onClick = { languageMenu = false; controller.language(choice) }) }
            }
        }
    }
    if (scanning) PairingScanner(strings, { scanning = false }, { paste() }, { paste(true) }, ::acceptLink)
    if (pasting) PastePairingLink(strings, cameraUnavailable, { pasting = false }, ::acceptLink)
    replacement?.let { link ->
        PaperPrompt(strings.text("使用新的配对证书？", "Use the new pairing certificate?"), { replacement = null }, body = {
            Text(strings.text("证书与上次连接不同。请确认配对链接来自你要连接的电脑。",
                "This certificate differs from the previous one. Confirm that the link came from the computer you want to connect to."))
        }, actions = {
            PaperPromptAction(strings.text("取消", "Cancel"), { replacement = null })
            PaperPromptAction(strings.text("继续配对", "Continue pairing"), { replacement = null; pair(link, true) }, primary = true)
        })
    }
}

fun connectionError(code: String, strings: Strings): String = when (code) {
    "INVALID_PAIRING_LINK" -> strings.text("请粘贴从电脑复制的完整配对链接。", "Paste the full pairing link from your computer.")
    "PAIRING_REJECTED" -> strings.text("配对码已失效，请在电脑上刷新后再扫。", "Refresh the pairing code on your computer and scan again.")
    "LAN_REPAIR_REQUIRED" -> strings.text("请在电脑上刷新二维码，重新配对。", "Refresh the code on your computer and pair again.")
    "LAN_CONNECTION_FAILED" -> strings.text("无法连接电脑。请确认在同一 Wi-Fi，或重新扫码更新地址。", "Could not reach your computer. Join the same Wi-Fi or scan again to update the address.")
    "SETUP_TOKEN_REJECTED" -> strings.text("认领令牌无效。", "The setup token is invalid.")
    "MIGRATING_FROM_MEMOS" -> strings.text("请完成 Memos 数据迁移后登录。", "Complete the Memos migration to sign in.")
    "LOCAL_REMOVE_FAILED" -> strings.text("本机数据清理未完成，请重试。", "Local cleanup is incomplete. Try again.")
    "HTTPS_REQUIRED" -> strings.text("服务地址需要使用 HTTPS。", "Use an HTTPS server address.")
    "INVALID_ORIGIN" -> strings.text("请填写不含路径的服务地址。", "Enter a server address without a path.")
    "SESSION_UNAUTHORIZED", "INVALID_CREDENTIALS", "AUTHENTICATION_FAILED" -> strings.text("请检查用户名和密码后重新登录。", "Check your username and password, then sign in again.")
    "ACCOUNT_CHANGED" -> strings.text("服务账号已变化，请重新登录。", "The server account changed. Sign in again.")
    "RATE_LIMITED" -> strings.text("请求过于频繁，请稍后重试。", "Too many requests. Try again later.")
    "CSRF_REJECTED", "ORIGIN_REJECTED" -> strings.text("服务连接校验失败，请检查服务地址。", "Connection validation failed. Check the server address.")
    "INCOMPATIBLE_CORE" -> strings.text("此服务未提供兼容的笔记接口。", "This server does not provide a compatible notes API.")
    "INVALID_PAGE_TOKEN", "SOURCE_CHANGED" -> strings.text("笔记列表已变化，请刷新后重试。", "Notes changed. Refresh and try again.")
    else -> strings.text("无法连接服务，请检查地址和网络后重试。", "Could not connect. Check the address and network, then retry.")
}
