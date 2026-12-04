package io.github.danielpereod.opdshelf.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.danielpereod.opdshelf.R

/** Offers the new version of the app, then shows its download until the installer opens. */
@Composable
fun UpdateDialog(update: UpdateState, library: LibraryViewModel) {
    val progress = update.progress
    val offer = update.offer
    if (progress != null) {
        AlertDialog(
            // Only Cancel stops it, so a tap beside it does not throw the download away
            onDismissRequest = {},
            title = { Text(stringResource(R.string.update_downloading), color = shelf.fg) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    LinearProgressIndicator(
                        progress = { progress }, modifier = Modifier.fillMaxWidth(),
                        color = shelf.fg, trackColor = shelf.soft,
                    )
                    Text("${(progress * 100).toInt()} %", color = shelf.muted, fontSize = TextSize.label)
                }
            },
            confirmButton = {
                TextButton(onClick = { library.cancelUpdate() }) { Text(stringResource(R.string.cancel), color = shelf.fg) }
            },
            containerColor = shelf.pane,
            shape = RoundedCornerShape(12.dp),
        )
    } else if (update.ask && offer != null) {
        AlertDialog(
            onDismissRequest = { library.updateLater() },
            title = { Text(stringResource(R.string.update_title), color = shelf.fg) },
            text = {
                Text(
                    if (offer.name.isNotEmpty()) stringResource(R.string.update_text, offer.name)
                    else stringResource(R.string.update_text_unnamed),
                    color = shelf.muted, lineHeight = 20.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = { library.startUpdate() }) {
                    Text(stringResource(R.string.update_now), color = shelf.fg, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { library.updateLater() }) { Text(stringResource(R.string.later), color = shelf.fg) }
            },
            containerColor = shelf.pane,
            shape = RoundedCornerShape(12.dp),
        )
    }
}
