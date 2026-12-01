package io.github.fermin214.moerise.presentation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun InformationOverlay(title: String, strings: Strings, onDismiss: () -> Unit, tag: String,
    content: @Composable ColumnScope.() -> Unit) {
    PaperDialog(onDismiss, Modifier.height(700.dp).testTag(tag), windowPadding = 8.dp, bordered = true) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        IconButton(onDismiss, modifier = Modifier.testTag("${tag}_close")) { WebIcon(WebIcon.Close, strings.text("关闭", "Close")) }
                    }
                    content()
                }
    }
}
