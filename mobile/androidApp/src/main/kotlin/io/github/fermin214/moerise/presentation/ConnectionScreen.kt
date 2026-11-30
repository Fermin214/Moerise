package io.github.fermin214.moerise.presentation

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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun ConnectionScreen(controller: SessionController, strings: Strings, onConnected: () -> Unit = {}) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val state by controller.state.collectAsState()
    val language by controller.language.collectAsState()
    var origin by rememberSaveable(state.profile?.origin) { mutableStateOf(state.profile?.origin ?: "") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var setupToken by remember(origin) { mutableStateOf("") }
    var passwordShown by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    var changingServer by remember(state.profile?.origin) { mutableStateOf(state.profile == null) }
    var languageMenu by remember { mutableStateOf(false) }
    val setup = state.setupOrigin == origin
    val canLogin = !state.busy && origin.isNotBlank() && username.isNotBlank() && password.isNotBlank() &&
        (!setup || setupToken.isNotBlank())
    fun submitLogin() {
        if (canLogin) {
            focusManager.clearFocus()
            keyboard?.hide()
            submitted = true
            passwordShown = false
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
                Text("Moerise", modifier = Modifier.padding(start = 1.6.dp, top = 12.dp), fontFamily = FontFamily.Serif,
                    fontSize = 23.sp, letterSpacing = 1.6.sp, color = MoeriseColors.BrandInk)
                Spacer(Modifier.height(36.dp))
                Column(verticalArrangement = Arrangement.spacedBy(paperFormSpacing)) {
                    if (changingServer) PaperTextField(
                        origin, { origin = it }, strings.text("服务地址", "Server address"),
                        "server_origin", !state.busy, placeholder = "https://notes.example.org",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    ) else TextButton(onClick = { changingServer = true }, enabled = !state.busy, modifier = Modifier.testTag("server_change")) {
                        Text(strings.text("更换服务器", "Change server"))
                    }
                    if (setup) PaperTextField(
                        setupToken, { setupToken = it }, strings.text("认领令牌", "Setup token"),
                        "server_setup_token", !state.busy, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    PaperTextField(
                        username, { username = it }, strings.text("用户名", "Username"),
                        "server_username", !state.busy,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None),
                    )
                    PaperTextField(
                        password, { password = it }, strings.text("密码", "Password"),
                        "server_password", !state.busy,
                        visualTransformation = if (passwordShown && !state.busy) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        onSubmit = ::submitLogin,
                        trailing = {
                            LightIconButton(if (passwordShown) WebIcon.EyeOff else WebIcon.Eye,
                                if (passwordShown) strings.text("隐藏密码", "Hide password") else strings.text("显示密码", "Show password"),
                                { passwordShown = !passwordShown }, Modifier.testTag("toggle_password"), enabled = !state.busy)
                        },
                    )
                }
                Spacer(Modifier.height(28.dp))
                state.error?.let {
                    Text(connectionError(it, strings), Modifier.align(Alignment.Start).padding(bottom = 8.dp),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                WebAction(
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
            }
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
}

fun connectionError(code: String, strings: Strings): String = when (code) {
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
