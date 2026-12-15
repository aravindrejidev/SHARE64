package com.share64.app.mobile.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.share64.app.core.Formatting
import com.share64.app.core.MarkdownLite
import com.share64.app.core.MdBlock
import com.share64.app.core.UpdateInfo
import com.share64.app.core.UpdateManager
import com.share64.app.core.UpdateState
import com.share64.app.core.updateInfo
import com.share64.app.core.R as CoreR

/**
 * "Update available" bottom sheet: what changes (version, size, processor, source), the release notes, download
 * progress and the install buttons.
 *
 * Layout: a fixed header, ONE scrolling area in the middle, and the status and buttons pinned at the bottom.
 * There is deliberately no second scroll area inside the first, no size animation around the scrolling part and no
 * stretch overscroll on it: pulling past the end used to make the sheet's own drag, the nested scrolls and the
 * overscroll effect fight each other, so the sheet kept shaking. Now past the end simply does nothing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateSheet(state: UpdateState, currentVersion: String, onDismiss: () -> Unit) {
    val update = state.updateInfo ?: return
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val blocks = remember(update.notes) { MarkdownLite.parse(update.notes) }
    // The cards come in one after another, once, when the sheet opens.
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        SheetHeader(state, onClose = onDismiss)

        // The only part that scrolls. Stretch overscroll is off here (see above).
        CompositionLocalProvider(LocalOverscrollFactory provides null) {
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                AppCard(update, currentVersion, modifier = Modifier.staggerIn(0, shown))
                StatTiles(update, modifier = Modifier.staggerIn(1, shown))
                ChangelogCard(update.version, blocks, modifier = Modifier.staggerIn(2, shown))
            }
        }

        // Progress and notices sit above the buttons, so they are always in view.
        val hasStatus = state is UpdateState.Downloading || state is UpdateState.Installing ||
            state is UpdateState.NeedsPermission || state is UpdateState.Failed ||
            (state is UpdateState.Ready && state.note != null)
        AnimatedVisibility(
            visible = hasStatus,
            enter = fadeIn(tween(220)) + expandVertically(tween(260)),
            exit = fadeOut(tween(160)) + shrinkVertically(tween(200)),
        ) {
            Box(modifier = Modifier.padding(horizontal = 20.dp).padding(top = 8.dp)) { StatusArea(state) }
        }

        Actions(
            state = state,
            update = update,
            onDismiss = onDismiss,
            onOpenSettings = { UpdateManager.openInstallSettings(context) },
            onOpenGitHub = { openReleasePage(context, update.pageUrl) },
            modifier = Modifier.padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 24.dp),
        )
    }
}

/** Opens the release page in the browser. Only https links, and a phone without a browser just does nothing. */
private fun openReleasePage(context: android.content.Context, url: String) {
    if (!url.startsWith("https://")) return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // no browser installed
    }
}

/** Fades the element in while it slides up a little. [index] staggers neighbours; [visible] starts it. */
@Composable
private fun Modifier.staggerIn(index: Int, visible: Boolean): Modifier {
    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(durationMillis = 420, delayMillis = index.coerceIn(0, 6) * 80, easing = FastOutSlowInEasing),
        label = "stagger",
    )
    return this.graphicsLayer {
        alpha = progress
        translationY = (1f - progress) * 36.dp.toPx()
    }
}

private fun chipLabel(state: UpdateState): String = when (state) {
    is UpdateState.Downloading -> "DOWNLOADING"
    is UpdateState.Ready -> "READY TO INSTALL"
    is UpdateState.NeedsPermission -> "ONE MORE STEP"
    is UpdateState.Installing -> "INSTALLING"
    is UpdateState.Failed -> "UPDATE FAILED"
    else -> "UPDATE AVAILABLE"
}

/** The chip on the left says where the update is; the round button on the right closes the sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SheetHeader(state: UpdateState, onClose: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val failed = state is UpdateState.Failed
    val spin = rememberInfiniteTransition(label = "sparkle")
    val glow = spin.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.18f,
        animationSpec = infiniteRepeatable(tween(1300, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "sparkleScale",
    )
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = if (failed) scheme.errorContainer else scheme.primaryContainer,
            contentColor = if (failed) scheme.onErrorContainer else scheme.onPrimaryContainer,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    ShareIcons.Sparkle,
                    contentDescription = null,
                    modifier = Modifier
                        .size(18.dp)
                        .graphicsLayer {
                            scaleX = glow.value
                            scaleY = glow.value
                        },
                )
                AnimatedContent(
                    targetState = chipLabel(state),
                    transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) },
                    label = "chipLabel",
                ) { label ->
                    Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }
            }
        }
        Surface(
            onClick = onClose,
            shape = CircleShape,
            color = scheme.surfaceContainerHighest,
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Close, contentDescription = "Close", modifier = Modifier.padding(10.dp).size(24.dp))
            }
        }
    }
}

/** The app's logo, its name with the new version, and "from \u2192 to". */
@Composable
private fun AppCard(update: UpdateInfo, currentVersion: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val breathe = rememberInfiniteTransition(label = "logo")
    val lift = breathe.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "logoLift",
    )
    Surface(shape = RoundedCornerShape(32.dp), color = scheme.surfaceContainerHigh, modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(76.dp)
                    .graphicsLayer {
                        // a slow float, so the card feels alive without anything moving in the layout
                        translationY = -3.dp.toPx() * lift.value
                    }
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xFF070607)),
            ) {
                Image(
                    painter = painterResource(CoreR.drawable.logo_mark),
                    contentDescription = null,
                    modifier = Modifier.padding(16.dp),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("SHARE64 v${update.version}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                VersionChange(currentVersion, update.version)
            }
        }
    }
}

@Composable
private fun VersionChange(current: String, latest: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(20.dp), color = scheme.surfaceContainerHighest) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("v$current", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
            Icon(
                Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = "to",
                tint = scheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Text("v$latest", style = MaterialTheme.typography.labelLarge, color = scheme.primary, fontWeight = FontWeight.Bold)
        }
    }
}

/** Three small facts: which build (processor), how big, and where it comes from. */
@Composable
private fun StatTiles(update: UpdateInfo, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StatTile(
            icon = ShareIcons.Chip,
            value = update.abiLabel.ifBlank { "Universal" },
            caption = "Target ABI",
            modifier = Modifier.weight(1f),
        )
        StatTile(
            icon = ShareIcons.Download,
            value = if (update.assetSize > 0) Formatting.bytes(update.assetSize) else "\u2014",
            caption = "Package size",
            modifier = Modifier.weight(1f),
        )
        StatTile(
            icon = Icons.Default.CheckCircle,
            value = "Official",
            caption = "GitHub",
            iconTint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StatTile(
    icon: ImageVector,
    value: String,
    caption: String,
    modifier: Modifier = Modifier,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(26.dp), color = scheme.surfaceContainerHigh, modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(22.dp))
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            Text(caption, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 1)
        }
    }
}

/** The release notes. They are part of the sheet's one scroll area, so the card grows to fit them. */
@Composable
private fun ChangelogCard(version: String, blocks: List<MdBlock>, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(32.dp), color = scheme.surfaceContainerHigh, modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Changelog", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("\u2022 v$version", style = MaterialTheme.typography.bodyMedium, color = scheme.primary)
            }
            if (blocks.isEmpty()) {
                Text(
                    "No release notes were published for this version.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            } else {
                MarkdownView(blocks = blocks)
            }
        }
    }
}

@Composable
private fun StatusArea(state: UpdateState) {
    val scheme = MaterialTheme.colorScheme
    when (state) {
        is UpdateState.Downloading -> {
            val fraction = if (state.total > 0) (state.downloaded.toFloat() / state.total).coerceIn(0f, 1f) else null
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WavyProgress(progress = fraction)
                Text(
                    if (state.total > 0) "${Formatting.bytes(state.downloaded)} of ${Formatting.bytes(state.total)} \u00B7 ${(fraction ?: 0f).times(100).toInt()}%"
                    else Formatting.bytes(state.downloaded),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        is UpdateState.Installing -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ExpressiveLoading(indicatorSize = 36.dp)
            Text("Waiting for Android to install\u2026 confirm if it asks.", style = MaterialTheme.typography.bodyMedium)
        }
        is UpdateState.NeedsPermission -> NoticeCard(
            "Android needs your permission, once, to let SHARE64 install its own updates. " +
                "Turn on \u201CAllow from this source\u201D, then come back.",
            scheme.secondaryContainer,
            scheme.onSecondaryContainer,
        )
        is UpdateState.Ready -> state.note?.let { NoticeCard(it, scheme.secondaryContainer, scheme.onSecondaryContainer) }
        is UpdateState.Failed -> NoticeCard(state.message, scheme.errorContainer, scheme.onErrorContainer)
        else -> Unit
    }
}

@Composable
private fun NoticeCard(text: String, container: Color, content: Color) {
    Surface(shape = MaterialTheme.shapes.medium, color = container, contentColor = content, modifier = Modifier.fillMaxWidth()) {
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(16.dp))
    }
}

/** The buttons, pinned at the bottom: GitHub (release page) on the left, the main action on the right. */
@Composable
private fun Actions(
    state: UpdateState,
    update: UpdateInfo,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenGitHub: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (state) {
            is UpdateState.Available -> {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ExpressiveButton(onClick = onOpenGitHub, kind = ButtonKind.Outlined, enabled = update.pageUrl.startsWith("https://")) {
                        Icon(ShareIcons.GitHub, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("GitHub", maxLines = 1, modifier = Modifier.padding(start = 6.dp))
                    }
                    ExpressiveButton(onClick = { UpdateManager.startUpdate() }, modifier = Modifier.weight(1f)) {
                        Icon(ShareIcons.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text("Download Update", maxLines = 1, modifier = Modifier.padding(start = 8.dp))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ExpressiveButton(onClick = onDismiss, kind = ButtonKind.Text) { Text("Later") }
                    ExpressiveButton(onClick = { UpdateManager.skipThisVersion() }, kind = ButtonKind.Text) { Text("Skip this version") }
                }
            }
            is UpdateState.Downloading -> ExpressiveButton(onClick = { UpdateManager.cancelDownload() }, kind = ButtonKind.Tonal, modifier = Modifier.fillMaxWidth()) {
                Text("Cancel")
            }
            is UpdateState.Ready -> Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ExpressiveButton(onClick = onDismiss, kind = ButtonKind.Outlined) { Text("Later") }
                ExpressiveButton(onClick = { UpdateManager.startUpdate() }, modifier = Modifier.weight(1f)) {
                    Icon(ShareIcons.Download, contentDescription = null, modifier = Modifier.size(22.dp))
                    Text("Install now", modifier = Modifier.padding(start = 10.dp))
                }
            }
            is UpdateState.NeedsPermission -> Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ExpressiveButton(onClick = onDismiss, kind = ButtonKind.Outlined) { Text("Later") }
                ExpressiveButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) { Text("Open settings") }
            }
            is UpdateState.Installing -> ExpressiveButton(onClick = onDismiss, kind = ButtonKind.Text) { Text("Hide") }
            is UpdateState.Failed -> Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ExpressiveButton(onClick = onDismiss, kind = ButtonKind.Outlined) { Text("Close") }
                ExpressiveButton(onClick = { UpdateManager.startUpdate() }, modifier = Modifier.weight(1f)) { Text("Try again") }
            }
            else -> Unit
        }
    }
}
