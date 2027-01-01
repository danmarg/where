package net.af0.where

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.compose.stringResource
import net.af0.where.e2ee.FriendEntry
import net.af0.where.e2ee.InvitePublicKey
import net.af0.where.e2ee.toHex
import net.af0.where.shared.MR

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun FriendsSheet(
    friends: List<FriendEntry>,
    diagnosticLog: List<String> = emptyList(),
    pendingInvites: List<net.af0.where.e2ee.PendingInviteView>,
    displayName: String,
    onDisplayNameChange: (String) -> Unit,
    pausedFriendIds: Set<String>,
    friendLastPing: Map<String, Long>,
    friendExpiresAt: Map<String, Long> = emptyMap(),
    onSetFriendExpiry: (id: String, expiresAt: Long?) -> Unit = { _, _ -> },
    onTogglePause: (String) -> Unit,
    onCreateInvite: () -> Unit,
    onCancelInvite: (InvitePublicKey) -> Unit,
    onScanQr: () -> Unit,
    onRename: (String, String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit,
    onZoomTo: (String) -> Unit = {},
) {
    var confirmDeleteFriend by remember { mutableStateOf<FriendEntry?>(null) }
    var renameFriend by remember { mutableStateOf<FriendEntry?>(null) }
    var debugExpandedFriendId by remember { mutableStateOf<String?>(null) }
    var showDiagnosticLog by remember { mutableStateOf(false) }
    var showAcknowledgements by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current

    // Live countdown for any active per-friend timer. Recomposing rows that read
    // [nowSecTicker] re-evaluate their "Sharing for Xh Ym" labels each minute.
    // Keyed on the whole map: any change cancels-and-restarts this effect, which is
    // also the stop signal — when the map empties, the new launch sees no work to
    // do. The loop body therefore doesn't need its own exit condition; the
    // captured-snapshot of `friendExpiresAt` would be stale anyway.
    var nowSecTicker by remember { mutableStateOf(System.currentTimeMillis() / 1000L) }
    androidx.compose.runtime.LaunchedEffect(friendExpiresAt) {
        if (friendExpiresAt.isEmpty()) return@LaunchedEffect
        while (true) {
            nowSecTicker = System.currentTimeMillis() / 1000L
            kotlinx.coroutines.delay(60_000L)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(MR.strings.friends), style = MaterialTheme.typography.titleLarge)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = {
                        onDismiss()
                        onCreateInvite()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.QrCode, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(" " + stringResource(MR.strings.invite))
                }
                FilledTonalButton(
                    onClick = {
                        onDismiss()
                        onScanQr()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(" " + stringResource(MR.strings.scan))
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (friends.isNotEmpty()) {
                    item {
                        Text(
                            stringResource(MR.strings.friends) + " (${friends.size})",
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                        )
                    }
                    items(friends, key = { it.id }) { friend ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .combinedClickable(
                                            onClick = {
                                                onZoomTo(friend.id)
                                                onDismiss()
                                            },
                                            onLongClick = {
                                                debugExpandedFriendId =
                                                    if (debugExpandedFriendId == friend.id) null else friend.id
                                            },
                                        ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        if (friend.isConfirmed) {
                                            friend.name
                                        } else {
                                            "${friend.name} (" + stringResource(MR.strings.pending) + ")"
                                        },
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        friend.safetyNumber,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val nowSec = System.currentTimeMillis() / 1000L
                                    val display =
                                        friend.displayState(
                                            nowSeconds = nowSec,
                                            lastPingSeconds = friendLastPing[friend.id]?.let { it / 1000L },
                                        )
                                    Text(
                                        peerSubtitleText(display),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (friend.mayNeedRepair) {
                                        Text(
                                            stringResource(MR.strings.friend_may_need_repair_warning),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    } else if (friend.isStale) {
                                        Text(
                                            stringResource(MR.strings.stale_friend_warning),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                    val expiresAt = friendExpiresAt[friend.id]
                                    if (expiresAt != null) {
                                        val rem = (expiresAt - nowSecTicker).coerceAtLeast(0L)
                                        val h = rem / 3600
                                        val m = (rem % 3600) / 60
                                        val left = if (h > 0) "${h}h ${m}m" else "${m}m"
                                        Text(
                                            stringResource(MR.strings.sharing_for_remaining, left),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }

                                val isPaused = friend.id in pausedFriendIds
                                IconButton(onClick = { onTogglePause(friend.id) }) {
                                    Icon(
                                        if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                        contentDescription =
                                            if (isPaused) stringResource(MR.strings.resume) else stringResource(MR.strings.pause),
                                    )
                                }

                                FriendOverflowMenu(
                                    friend = friend,
                                    isPaused = isPaused,
                                    hasTimer = friendExpiresAt[friend.id] != null,
                                    onRename = { renameFriend = friend },
                                    onRemove = { confirmDeleteFriend = friend },
                                    onShareFor = { durationSec ->
                                        if (durationSec == null) {
                                            onSetFriendExpiry(friend.id, null)
                                        } else {
                                            onSetFriendExpiry(friend.id, (System.currentTimeMillis() / 1000L) + durationSec)
                                        }
                                    },
                                )
                            }
                            if (debugExpandedFriendId == friend.id) {
                                val recvToken = friend.session.recvToken.toHex().take(8)
                                val sendToken = friend.session.sendToken.toHex().take(8)
                                Column(modifier = Modifier.padding(start = 4.dp, top = 2.dp)) {
                                    Text(
                                        "recv: ${timeAgoStringFromSeconds(
                                            friend.lastRecvTs,
                                        )}  sent: ${timeAgoStringFromSeconds(friend.lastSentTs)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        "recvTok: $recvToken  sendTok: $sendToken",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        "poll: ${timeAgoStringFromSeconds(friend.lastPollTs)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val caughtUp = if (friend.isCaughtUp) "YES" else "no"
                                    Text(
                                        "caughtUp: $caughtUp",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                } else if (pendingInvites.isEmpty()) {
                    item {
                        Text(
                            stringResource(MR.strings.no_friends_yet),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (diagnosticLog.isNotEmpty() && debugExpandedFriendId != null) {
                    item {
                        Text(
                            if (showDiagnosticLog) "▾ Events" else "▸ Events (${diagnosticLog.size})",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color =
                                if (diagnosticLog.any { it.contains("FAIL") || it.contains("DESYNC") || it.contains("STORAGE") }) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            modifier =
                                Modifier
                                    .padding(start = 4.dp, top = 8.dp)
                                    .clickable { showDiagnosticLog = !showDiagnosticLog },
                        )
                        if (showDiagnosticLog) {
                            Column(modifier = Modifier.padding(start = 4.dp, top = 2.dp)) {
                                diagnosticLog.forEach { event ->
                                    Text(
                                        event,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color =
                                            if (event.contains("FAIL") || event.contains("DESYNC") || event.contains("STORAGE")) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            FlowRow(
                modifier = Modifier.align(Alignment.CenterHorizontally),
                horizontalArrangement = Arrangement.Center,
            ) {
                FooterLink(stringResource(MR.strings.privacy_policy)) {
                    // Throws if no app can open a web link; there's nothing else to do then.
                    runCatching { uriHandler.openUri(PRIVACY_POLICY_URL) }
                }
                FooterLink(stringResource(MR.strings.open_source_licenses)) { showAcknowledgements = true }
            }
        }
    }

    if (showAcknowledgements) {
        AcknowledgementsDialog(onDismiss = { showAcknowledgements = false })
    }

    confirmDeleteFriend?.let { friend ->
        AlertDialog(
            onDismissRequest = { confirmDeleteFriend = null },
            title = { Text(stringResource(MR.strings.remove_friend_title)) },
            text = { Text(stringResource(MR.strings.remove_friend_message, friend.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRemove(friend.id)
                        confirmDeleteFriend = null
                    },
                ) {
                    Text(stringResource(MR.strings.remove), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteFriend = null }) {
                    Text(stringResource(MR.strings.cancel))
                }
            },
        )
    }

    renameFriend?.let { friend ->
        var newName by remember { mutableStateOf(friend.name) }
        AlertDialog(
            onDismissRequest = { renameFriend = null },
            title = { Text(stringResource(MR.strings.rename_friend_title)) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text(stringResource(MR.strings.friend_name_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRename(friend.id, newName)
                        renameFriend = null
                    },
                ) {
                    Text(stringResource(MR.strings.rename))
                }
            },
            dismissButton = {
                TextButton(onClick = { renameFriend = null }) {
                    Text(stringResource(MR.strings.cancel))
                }
            },
        )
    }
}

@Composable
private fun FriendOverflowMenu(
    friend: FriendEntry,
    isPaused: Boolean,
    hasTimer: Boolean,
    onRename: () -> Unit,
    onRemove: () -> Unit,
    onShareFor: (durationSec: Long?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    IconButton(onClick = { expanded = true }) {
        Icon(Icons.Default.MoreVert, contentDescription = stringResource(MR.strings.more_options))
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
        // Share-for entries (irrelevant when paused — a paused friend gets nothing regardless).
        if (!isPaused) {
            Text(
                stringResource(MR.strings.stop_sharing_after),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
            DropdownMenuItem(
                text = { Text(stringResource(MR.strings.share_for_30m)) },
                leadingIcon = { Icon(Icons.Default.Schedule, contentDescription = null) },
                onClick = {
                    expanded = false
                    onShareFor(30 * 60L)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(MR.strings.share_for_1h)) },
                onClick = {
                    expanded = false
                    onShareFor(60 * 60L)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(MR.strings.share_for_4h)) },
                onClick = {
                    expanded = false
                    onShareFor(4 * 60 * 60L)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(MR.strings.share_for_8h)) },
                onClick = {
                    expanded = false
                    onShareFor(8 * 60 * 60L)
                },
            )
            if (hasTimer) {
                DropdownMenuItem(
                    text = { Text(stringResource(MR.strings.share_indefinitely)) },
                    onClick = {
                        expanded = false
                        onShareFor(null)
                    },
                )
            }
            HorizontalDivider()
        }
        DropdownMenuItem(
            text = { Text(stringResource(MR.strings.rename)) },
            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
            onClick = {
                expanded = false
                onRename()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(MR.strings.remove), color = MaterialTheme.colorScheme.error) },
            leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            onClick = {
                expanded = false
                onRemove()
            },
        )
    }
}

@Composable
private fun FooterLink(
    text: String,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private data class License(val name: String, val copyright: String, val spdx: String)

private val LICENSES =
    listOf(
        License("libsodium", "Copyright (c) 2013-2024 Frank Denis", "ISC"),
        License(
            "multiplatform-crypto-libsodium-bindings",
            "Copyright (c) 2020 Ugljesa Jovanovic",
            "Apache-2.0",
        ),
        License("Ktor", "Copyright (c) JetBrains s.r.o.", "Apache-2.0"),
        License(
            "Kotlin Coroutines / Serialization",
            "Copyright (c) JetBrains s.r.o.",
            "Apache-2.0",
        ),
        License("ZXing", "Copyright (c) 2007 Sean Owen", "Apache-2.0"),
        License("SQLDelight", "Copyright (c) 2016 Square, Inc.", "Apache-2.0"),
        License("MOKO Resources", "Copyright (c) 2019 IceRock Development", "Apache-2.0"),
        License("MapLibre Native", "Copyright (c) 2021-2024 MapLibre Contributors", "BSD-2-Clause"),
        License(
            "Accompanist",
            "Copyright (c) 2020 The Android Open Source Project",
            "Apache-2.0",
        ),
    )

@Composable
private fun AcknowledgementsDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.open_source_licenses)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LICENSES.forEach { lib ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(lib.name, style = MaterialTheme.typography.labelMedium)
                        Text(
                            lib.copyright,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            lib.spdx,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.close)) }
        },
    )
}
