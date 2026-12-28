package com.share64.app.mobile.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.share64.app.core.ReceivedNote
import com.share64.app.core.SpaceCheck
import com.share64.app.core.TextNotes
import com.share64.app.core.TransferItem
import com.share64.app.mobile.IncomingOffer
import com.share64.app.mobile.MainUiState
import com.share64.app.mobile.MainViewModel
import com.share64.network.DiscoveryStatus
import com.share64.core.TransferState

/**
 * The Receive tab: the name other devices see, a button to scan a QR code, and the devices that are
 * waiting for you to say yes to a file. Files that are coming in, or arrived, are listed below them.
 */
@Composable
fun ReceiveScreen(
    vm: MainViewModel,
    state: MainUiState,
    padding: PaddingValues,
    onOpenSettings: () -> Unit,
    onOpenScan: () -> Unit,
    onSharingChange: (Boolean) -> Unit,
    onTurnOnSharing: () -> Unit,
) {
    val context = LocalContext.current
    val notes by vm.notes.collectAsStateWithLifecycle()
    val shortages by vm.spaceShortages.collectAsStateWithLifecycle()
    val incoming: List<TransferItem> = state.transfers.filter { !it.isSend && it.state != TransferState.OFFERED }
    LazyVerticalGrid(
        columns = GridCells.Fixed(1),
        // The status bar's height is padding of the list itself (not of its content), so what scrolls up is
        // cut off below the clock instead of running underneath it.
        modifier = Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 4.dp,
            bottom = padding.calculateBottomPadding() + 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            MainHeader(onOpenSettings)
        }

        if (needsNetworkNotice(state) && state.sharingEnabled) {
            item(key = "notice") {
                NetworkNotice(state, onTurnOnSharing)
            }
        }

        item(key = "name") {
            Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                SectionLabel("You'll appear as")
                NameCard(name = state.deviceName, sharingEnabled = state.sharingEnabled, onSharingChange = onSharingChange)
            }
        }

        item(key = "scan") {
            ExpressiveButton(onClick = onOpenScan, modifier = Modifier.fillMaxWidth()) {
                Icon(ShareIcons.QrCode, contentDescription = null, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text("Scan QR code")
            }
        }

        item(key = "waiting-title") {
            SectionHeader("Waiting to send", count = state.offers.size)
        }
        if (state.offers.isEmpty()) {
            item(key = "waiting-empty") {
                ReadyToReceive(sharingOff = !state.sharingEnabled, searching = state.status is DiscoveryStatus.Running)
            }
        } else {
            itemsIndexed(state.offers, key = { _, offer -> offer.id }) { index, offer ->
                OfferCard(
                    offer = offer,
                    index = index,
                    modifier = Modifier.animateItem(),
                    onAccept = { vm.accept(offer.id) },
                    onDecline = { vm.decline(offer.id) },
                    onBlock = { vm.blockSender(offer) },
                    shortage = shortages[offer.id],
                )
            }
        }

        if (notes.isNotEmpty()) {
            item(key = "notes-title") {
                SectionHeader("Received text", count = notes.size)
            }
            itemsIndexed(notes, key = { _, n -> "note-${n.id}" }) { index, note ->
                NoteCard(
                    note = note,
                    index = index,
                    modifier = Modifier.animateItem(),
                    onCopy = {
                        copyText(context, note.text)
                        vm.postMessage("Copied")
                    },
                    onOpenLink = { link ->
                        if (!openLink(context, link)) vm.postMessage("No app can open this link")
                    },
                    onDismiss = { vm.dismissNote(note.id) },
                )
            }
        }

        transferItems("Transfers", incoming, vm, context)
    }
}

/** A text or link from another device, shown as plain text. A link opens only when the person taps it. */
@Composable
private fun NoteCard(
    note: ReceivedNote,
    index: Int,
    onCopy: () -> Unit,
    onOpenLink: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = cardPalette(index + 1)
    val link = TextNotes.firstLink(note.text)
    BouncyCard(
        onClick = null,
        modifier = modifier.fillMaxWidth().popIn(index),
        color = p.container,
        contentColor = p.onContainer,
        restRadius = 36.dp,
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                CookieBadge(size = 48.dp, color = p.accent, lobes = 8, amplitude = 0.07f) {
                    Icon(ShareIcons.Link, contentDescription = null, tint = p.onAccent, modifier = Modifier.size(24.dp))
                }
                Text(
                    "Text from ${note.sender}",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(note.text, style = MaterialTheme.typography.bodyLarge, maxLines = 8, overflow = TextOverflow.Ellipsis)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                ExpressiveButton(onClick = onDismiss, kind = ButtonKind.Text) { Text("Dismiss") }
                ExpressiveButton(onClick = onCopy, kind = if (link == null) ButtonKind.Filled else ButtonKind.Tonal) { Text("Copy") }
                if (link != null) {
                    ExpressiveButton(onClick = { onOpenLink(link) }) { Text("Open link") }
                }
            }
        }
    }
}

private fun copyText(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("SHARE64", text))
}

/** Opens a web link in the person's browser. Only http and https links are ever passed in. */
private fun openLink(context: Context, link: String): Boolean {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/** This device's name as others see it, with the switch that turns sharing on and off. No other text. */
@Composable
private fun NameCard(name: String, sharingEnabled: Boolean, onSharingChange: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    BouncyCard(
        onClick = null,
        modifier = Modifier.fillMaxWidth(),
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        restRadius = 36.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CookieBadge(
                size = 56.dp,
                color = if (sharingEnabled) scheme.primary else scheme.outline,
                lobes = 8,
                amplitude = 0.07f,
            ) {
                Icon(
                    ShareIcons.Phone,
                    contentDescription = null,
                    tint = if (sharingEnabled) scheme.onPrimary else scheme.surface,
                    modifier = Modifier.size(28.dp),
                )
            }
            Text(
                text = name.ifBlank { "This device" },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = sharingEnabled, onCheckedChange = onSharingChange)
        }
    }
}

/** A device that wants to send a file: who, what, and Accept or Decline right on the card. */
@Composable
private fun OfferCard(
    offer: IncomingOffer,
    index: Int,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onBlock: () -> Unit,
    shortage: SpaceCheck.Shortage?,
    modifier: Modifier = Modifier,
) {
    val p = cardPalette(index)
    BouncyCard(
        onClick = null,
        modifier = modifier.fillMaxWidth().popIn(index),
        color = p.container,
        contentColor = p.onContainer,
        restRadius = 36.dp,
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                CookieBadge(size = 54.dp, color = p.accent, lobes = 8 + index % 3, amplitude = 0.08f, spin = true) {
                    Icon(ShareIcons.ArrowDown, contentDescription = null, tint = p.onAccent, modifier = Modifier.size(26.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(offer.sender, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = if (offer.files > 0) "Folder ${offer.fileName} \u00B7 ${offer.files} files \u00B7 ${offer.size}" else "${offer.fileName} \u00B7 ${offer.size}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = p.onContainer.copy(alpha = 0.78f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (offer.trusted) "Paired device" else "Not paired",
                        style = MaterialTheme.typography.labelMedium,
                        color = p.onContainer.copy(alpha = if (offer.trusted) 1f else 0.6f),
                    )
                }
            }
            if (shortage != null) {
                // The file will not fit: say so now, not after Accept was pressed and refused.
                Text(
                    text = SpaceCheck.describe(shortage),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ExpressiveButton(onClick = onDecline, kind = ButtonKind.Tonal, modifier = Modifier.weight(1f)) { Text("Decline") }
                ExpressiveButton(onClick = onAccept, enabled = shortage == null, modifier = Modifier.weight(1f)) { Text("Accept") }
            }
            if (offer.senderId != null) {
                ExpressiveButton(onClick = onBlock, kind = ButtonKind.Text, modifier = Modifier.fillMaxWidth()) {
                    Text("Block this device")
                }
            }
        }
    }
}

/** Nobody is sending right now. */
@Composable
private fun ReadyToReceive(sharingOff: Boolean, searching: Boolean) {
    val scheme = MaterialTheme.colorScheme
    BouncyCard(
        onClick = null,
        modifier = Modifier.fillMaxWidth(),
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        restRadius = 40.dp,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(modifier = Modifier.size(132.dp), contentAlignment = Alignment.Center) {
                if (searching && !sharingOff) PulseRings(color = scheme.primary)
                CookieBadge(size = 76.dp, color = scheme.tertiaryContainer, lobes = 10, amplitude = 0.07f, spin = !sharingOff) {
                    Icon(
                        ShareIcons.ArrowDown,
                        contentDescription = null,
                        tint = scheme.onTertiaryContainer,
                        modifier = Modifier.size(34.dp),
                    )
                }
            }
            Text(
                text = if (sharingOff) "Sharing is off" else "Ready to receive",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = if (sharingOff) {
                    "Turn the switch on to let other devices find you."
                } else {
                    "When someone picks you on their Send screen, they show up here."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}
