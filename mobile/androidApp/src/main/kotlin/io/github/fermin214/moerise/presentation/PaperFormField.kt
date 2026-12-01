package io.github.fermin214.moerise.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal val paperFormSpacing = 22.dp

@Composable
internal fun PaperPasswordField(
    value: String, onChange: (String) -> Unit, label: String, tag: String, enabled: Boolean, strings: Strings,
    placeholder: String = "", onlyWhenFilled: Boolean = false, visibilityTag: String = "${tag}_visibility",
    onSubmit: (() -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
) {
    var visible by remember(tag, enabled, value.isEmpty()) { mutableStateOf(false) }
    PaperTextField(value, onChange, label, tag, enabled, placeholder = placeholder,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        onSubmit = onSubmit, trailing = {
            if (!onlyWhenFilled || value.isNotEmpty() || trailing != null) Row(verticalAlignment = Alignment.CenterVertically) {
                if (!onlyWhenFilled || value.isNotEmpty()) {
                    LightIconButton(if (visible) WebIcon.EyeOff else WebIcon.Eye,
                        if (visible) strings.text("隐藏密码", "Hide password") else strings.text("显示密码", "Show password"),
                        { visible = !visible }, Modifier.testTag(visibilityTag), enabled = enabled)
                }
                trailing?.invoke()
            }
        })
}

@Composable
internal fun PaperFormField(
    label: String, tag: String, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null,
    showLabel: Boolean = true,
    content: @Composable () -> Unit,
) {
    Row(modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f).padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showLabel) Text(label, Modifier.testTag("${tag}_label"), style = MaterialTheme.typography.bodySmall, color = MoeriseColors.Muted)
            content()
        }
        trailing?.invoke()
    }
}

@Composable
internal fun PaperTextField(
    value: String, onChange: (String) -> Unit, label: String, tag: String, enabled: Boolean,
    modifier: Modifier = Modifier, placeholder: String = "", hint: String = "",
    keyboardOptions: KeyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
    visualTransformation: VisualTransformation = VisualTransformation.None, minLines: Int = 1,
    showLabel: Boolean = true,
    onSubmit: (() -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
) {
    val focus = LocalFocusManager.current
    val multiline = minLines > 1
    var focused by remember { mutableStateOf(false) }
    val style = MaterialTheme.typography.bodyLarge
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BasicTextField(
            value, onChange, singleLine = !multiline, minLines = minLines, enabled = enabled,
            keyboardOptions = keyboardOptions.copy(imeAction = when {
                multiline -> ImeAction.Default
                onSubmit != null -> ImeAction.Done
                else -> ImeAction.Next
            }),
            keyboardActions = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Next) }, onDone = { onSubmit?.invoke() }),
            visualTransformation = visualTransformation,
            textStyle = style.copy(color = MoeriseColors.Ink.copy(alpha = if (enabled) 1f else .5f)),
            cursorBrush = SolidColor(MoeriseColors.Accent),
            modifier = Modifier.fillMaxWidth().drawerGestureRegion().onFocusChanged { focused = it.isFocused }
                .then(if (multiline) Modifier else Modifier.paperFieldUnderline(focused))
                .testTag(tag).semantics { contentDescription = label },
            decorationBox = { input ->
                PaperFormField(label, tag, trailing = trailing, showLabel = showLabel) {
                    val surface = if (multiline) Modifier.background(MoeriseColors.SurfaceMuted, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp) else Modifier
                    Box(Modifier.fillMaxWidth().testTag(if (value.isEmpty()) "${tag}_empty" else "${tag}_filled").then(surface)) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, style = style,
                            color = MoeriseColors.InkColophon, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        input()
                    }
                }
            },
        )
        if (hint.isNotBlank()) Text(hint, style = MaterialTheme.typography.bodySmall, color = MoeriseColors.Muted)
    }
}
