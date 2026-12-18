package io.github.fermin214.moerise.presentation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun PaperDialog(
    onDismiss: () -> Unit, modifier: Modifier = Modifier, windowPadding: Dp? = null,
    windowTag: String? = null, bordered: Boolean = false, content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = windowPadding == null)) {
        val panel: @Composable () -> Unit = {
            Surface(modifier.widthIn(max = 560.dp).fillMaxWidth().platformTestTags(),
                shape = RoundedCornerShape(14.dp), color = MoeriseColors.SheetSurface,
                border = if (bordered) BorderStroke(1.dp, MoeriseColors.CardBorder) else null, content = content)
        }
        if (windowPadding == null) panel()
        else {
            val dismiss by rememberUpdatedState(onDismiss)
            Box(Modifier.fillMaxSize().then(if (windowTag == null) Modifier else Modifier.testTag(windowTag)),
                contentAlignment = Alignment.Center) {
                Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { dismiss() } })
                Box(Modifier.safeDrawingPadding().padding(windowPadding), contentAlignment = Alignment.Center) { panel() }
            }
        }
    }
}

@Composable
internal fun PaperPromptAction(
    label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    primary: Boolean = false, danger: Boolean = false,
) {
    when {
        danger -> PaperDangerButton(label, onClick, modifier, enabled = enabled)
        primary -> WebAction(label, onClick, modifier, enabled = enabled)
        else -> PaperSecondaryButton(label, onClick, modifier, enabled = enabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PaperPrompt(
    title: String, onDismiss: () -> Unit, modifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier, scrollBody: Boolean = true,
    body: (@Composable ColumnScope.() -> Unit)? = null, actions: @Composable FlowRowScope.() -> Unit,
) {
    PaperDialog(onDismiss, modifier, windowPadding = 24.dp) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(title, titleModifier, style = MaterialTheme.typography.titleLarge, color = MoeriseColors.Ink)
            if (body != null) Column(
                Modifier.weight(1f, fill = false).fillMaxWidth()
                    .then(if (scrollBody) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                verticalArrangement = Arrangement.spacedBy(10.dp), content = body,
            )
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                content = actions,
            )
        }
    }
}
