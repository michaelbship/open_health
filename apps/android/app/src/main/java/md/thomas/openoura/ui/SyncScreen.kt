package md.thomas.openoura.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import md.thomas.openoura.ble.BlePermissions
import md.thomas.openoura.ble.CompanionSyncManager
import md.thomas.openoura.ble.RingSync
import md.thomas.openoura.ble.SyncScorecard
import md.thomas.openoura.diag.Diagnostics
import md.thomas.openoura.store.RingKeyStore
import md.thomas.openoura.store.isValidRingKey

/**
 * Pairing instructions, the 32-hex ring-key field, the sync control and a copyable
 * diagnostics transcript. Port of `SyncView` in apps/ios/OuraApp/OuraApp.swift.
 */
@Composable
fun SyncScreen(ring: RingSync, onBack: () -> Unit, onSynced: () -> Unit) {
    val colors = Obs.colors
    val context = LocalContext.current
    var key by remember { mutableStateOf(RingKeyStore.load(context) ?: "") }
    var showDiagnostics by remember { mutableStateOf(false) }
    var permissionNote by remember { mutableStateOf<String?>(null) }
    var pendingAction by remember { mutableStateOf<String?>(null) }
    var keyCopied by remember { mutableStateOf(false) }
    val companionSupported = remember { CompanionSyncManager.isSupported(context) }
    var companionAssociated by remember {
        mutableStateOf(companionSupported && CompanionSyncManager.hasActiveAssociation(context))
    }
    var companionNote by remember { mutableStateOf<String?>(null) }
    var companionRequesting by remember { mutableStateOf(false) }
    var pendingCompanionRequest by remember { mutableStateOf(false) }

    val companionChooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        companionRequesting = false
        if (result.resultCode == Activity.RESULT_OK) {
            companionAssociated = CompanionSyncManager.onAssociationActivityResult(context)
            companionNote = if (companionAssociated) {
                "Companion Device association active — presence wake enabled."
            } else {
                "Association approved — refreshing status."
            }
        } else {
            companionAssociated = CompanionSyncManager.hasActiveAssociation(context)
            companionNote = "Companion Device association was cancelled."
        }
    }

    fun startCompanionAssociation() {
        companionRequesting = true
        companionNote = "Looking for your ring — keep it on its charger for the Android prompt…"
        CompanionSyncManager.requestAssociation(
            context = context,
            onChooserReady = { intentSender ->
                try {
                    companionChooserLauncher.launch(
                        IntentSenderRequest.Builder(intentSender).build()
                    )
                } catch (e: Exception) {
                    companionRequesting = false
                    companionNote = "Couldn't open Android companion prompt: ${e.message ?: e}"
                }
            },
            onAssociated = { mac ->
                companionRequesting = false
                companionAssociated = CompanionSyncManager.hasActiveAssociation(context)
                companionNote = if (mac != null) {
                    "Companion Device active for $mac — presence wake enabled."
                } else {
                    "Companion Device active — presence wake enabled."
                }
            },
            onFailure = { error ->
                companionRequesting = false
                companionAssociated = CompanionSyncManager.hasActiveAssociation(context)
                companionNote = "Couldn't associate ring: $error"
            },
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val wantsCompanion = pendingCompanionRequest
        pendingCompanionRequest = false
        // Only the Bluetooth grants gate the sync; a denied POST_NOTIFICATIONS just hides the
        // ongoing notification, so check the live grant state rather than the returned map.
        val action = pendingAction
        pendingAction = null
        if (BlePermissions.granted(context)) {
            permissionNote = null
            when {
                wantsCompanion -> startCompanionAssociation()
                action == "pair" -> ring.pair { minted ->
                    key = minted
                    keyCopied = false
                }
                else -> if (isValidRingKey(key)) ring.sync()
            }
        } else {
            permissionNote = BlePermissions.rationale()
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-sqlite3")
    ) { uri ->
        if (uri != null) ring.exportDatabase(uri)
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) ring.importDatabase(uri, onImported = onSynced)
    }

    // A completed sync should refresh what is on screen behind this sheet.
    LaunchedEffect(ring.lastSummary) {
        if (ring.lastSummary != null) {
            if (companionSupported) {
                companionAssociated = CompanionSyncManager.hasActiveAssociation(context)
            }
            onSynced()
        }
    }

    Sheet("Sync", onBack) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text(
                "Put the ring on its charger. A worn ring advertises only intermittently, and " +
                    "it holds a single Bluetooth link — if the official app is connected on " +
                    "another phone, nothing here will find it.",
                fontFamily = Obs.prose,
                fontSize = 14.sp,
                color = colors.ink2,
            )

            Rule("ring auth key")
            BasicTextField(
                value = key,
                onValueChange = {
                    key = it.trim()
                    // Persist as soon as it is a valid key, not only after a successful
                    // sync — so a typed key survives an app restart even if the first
                    // sync attempt fails or is interrupted. Stored Keystore-encrypted.
                    if (isValidRingKey(key)) RingKeyStore.save(context, key)
                },
                singleLine = true,
                textStyle = TextStyle(fontFamily = Obs.mono, fontSize = 14.sp, color = colors.ink),
                cursorBrush = SolidColor(colors.ink),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.rule.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 10.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (key.isEmpty()) "32 hex characters, or pair a factory-reset ring below."
                    else if (isValidRingKey(key)) "Looks like a valid key."
                    else "A ring key is exactly 32 hex characters — this one is ${key.length}.",
                    modifier = Modifier.weight(1f),
                    fontFamily = Obs.mono,
                    fontSize = 11.sp,
                    color = if (key.isEmpty() || isValidRingKey(key)) colors.muted else colors.bad,
                )
                if (isValidRingKey(key)) {
                    ActionRowInline(if (keyCopied) "copied" else "copy key") {
                        copyText(context, "open oura ring key", key)
                        keyCopied = true
                    }
                }
            }

            ActionRow(if (ring.busy) "Working…" else "Pair a factory-reset ring") {
                if (ring.busy || ring.exporting || ring.importing) return@ActionRow
                val toRequest = syncPermissionsToRequest(context)
                if (toRequest.isNotEmpty()) {
                    pendingAction = "pair"
                    permissionLauncher.launch(toRequest)
                } else {
                    ring.pair { minted ->
                        key = minted
                        keyCopied = false
                    }
                }
            }
            Text(
                "Mints and installs a new 16-byte key on a factory-reset ring sitting on its " +
                    "charger. Back up the key immediately — it cannot be read back off the ring.",
                fontFamily = Obs.prose,
                fontSize = 12.sp,
                color = colors.muted,
            )

            ActionRow(if (ring.busy) "Syncing…" else "Connect & Sync") {
                if (ring.busy || ring.exporting || ring.importing) return@ActionRow
                // Ask for any missing Bluetooth grants and — on API 33+ — notification
                // permission so the ongoing sync notification is visible. The sync starts
                // from the launcher callback once Bluetooth is granted.
                val toRequest = syncPermissionsToRequest(context)
                if (toRequest.isNotEmpty()) {
                    pendingAction = "sync"
                    permissionLauncher.launch(toRequest)
                } else {
                    ring.sync()
                }
            }
            permissionNote?.let {
                Text(it, fontFamily = Obs.prose, fontSize = 13.sp, color = colors.bad)
            }
            if (ring.status.isNotEmpty()) {
                Text(ring.status, fontFamily = Obs.mono, fontSize = 12.sp, color = colors.ink2)
            }
            ring.lastSummary?.let { report ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ObsStat("serial", report.serial)
                    ObsStat("events synced", "${report.eventsSynced}")
                    ObsStat("newly inserted", "${report.inserted}")
                    ObsStat("next cursor", "${report.nextCursor}")
                }
            }

            if (companionSupported) {
                Rule("background wake")
                ActionRow(
                    when {
                        companionRequesting -> "Waiting for ring prompt…"
                        companionAssociated -> "Background wake active (Companion Device)"
                        else -> "Enable background wake (Companion Device)"
                    }
                ) {
                    if (companionRequesting) return@ActionRow
                    if (companionAssociated) {
                        CompanionSyncManager.ensureObservingPresence(context)
                        companionAssociated = CompanionSyncManager.hasActiveAssociation(context)
                        companionNote = if (companionAssociated) {
                            "Companion Device presence observation refreshed."
                        } else {
                            "Companion Device association is no longer active — tap again to re-enable."
                        }
                    } else {
                        val toRequest = syncPermissionsToRequest(context)
                        if (toRequest.isNotEmpty()) {
                            pendingCompanionRequest = true
                            permissionLauncher.launch(toRequest)
                        } else {
                            startCompanionAssociation()
                        }
                    }
                }
                companionNote?.let {
                    Text(it, fontFamily = Obs.mono, fontSize = 11.sp, color = colors.ink2)
                }
                Text(
                    "Associates your ring with Android's Companion Device Manager so overnight " +
                        "background syncs aren't deferred by Doze. Put your ring on its charger " +
                        "for the one-time Android prompt.",
                    fontFamily = Obs.prose,
                    fontSize = 12.sp,
                    color = colors.muted,
                )
            }

            Rule("backup & import")
            ActionRow(if (ring.exporting) "Exporting…" else "Export database") {
                if (ring.busy || ring.exporting || ring.importing) return@ActionRow
                if (ring.canExportDatabase()) {
                    exportLauncher.launch("oura-backup.db")
                }
            }
            ActionRow(if (ring.importing) "Importing…" else "Import / merge database") {
                if (ring.busy || ring.exporting || ring.importing) return@ActionRow
                importLauncher.launch(arrayOf("*/*"))
            }
            Text(
                "Export writes a single self-contained SQLite snapshot. Import merges events " +
                    "and clock anchors without overwriting a paired ring's sync cursor. " +
                    "Auth keys stay in the Keystore and are never included.",
                fontFamily = Obs.prose,
                fontSize = 12.sp,
                color = colors.muted,
            )

            Rule("danger zone")
            ActionRow("Reset local sync database") { ring.resetLocalDatabase() }
            Text(
                "Deletes the synced database only. Your ring keeps its history, and the next " +
                    "sync drains it again from the start.",
                fontFamily = Obs.prose,
                fontSize = 12.sp,
                color = colors.muted,
            )

            Rule("diagnostics")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Segmented(
                    options = listOf("hide", "show"),
                    selectedIndex = if (showDiagnostics) 1 else 0,
                    onSelect = { showDiagnostics = it == 1 },
                )
                Spacer(Modifier.weight(1f))
                ActionRowInline("copy all") { copyDiagnostics(context) }
            }
            if (showDiagnostics) {
                val crashes = remember { Diagnostics.previousCrashes(context) }
                if (crashes.isNotEmpty()) {
                    Text(
                        "${crashes.size} previous crash log(s) retained; 'copy all' includes them.",
                        fontFamily = Obs.mono,
                        fontSize = 11.sp,
                        color = colors.bad,
                    )
                }
                Text(
                    Diagnostics.transcript().takeLast(20_000),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                        .background(colors.rule.copy(alpha = 0.25f), RoundedCornerShape(6.dp))
                        .padding(10.dp)
                        .verticalScroll(rememberScrollState()),
                    fontFamily = Obs.mono,
                    fontSize = 10.sp,
                    color = colors.ink2,
                )
            }
        }
    }
}

@Composable
private fun ActionRowInline(label: String, onClick: () -> Unit) {
    val colors = Obs.colors
    Text(
        label,
        modifier = Modifier
            .clickable(onClick = onClick)
            .background(colors.rule.copy(alpha = 0.3f), RoundedCornerShape(6.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        fontFamily = Obs.mono,
        fontSize = 12.sp,
        color = colors.ink,
    )
}

/**
 * The permissions to ask for before a manual sync: any missing Bluetooth grants, plus
 * POST_NOTIFICATIONS on API 33+ so the ongoing sync notification can show. The notification
 * grant is best-effort — a denial doesn't stop the sync, only hides its notification.
 */
private fun syncPermissionsToRequest(context: Context): Array<String> {
    val ble = BlePermissions.missing(context)
    val notif = if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
    return (ble + notif).toTypedArray()
}

private fun copyText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun copyDiagnostics(context: Context) {
    Diagnostics.flush()
    val scorecard = SyncScorecard.formatRecent(context, limit = 30)
    val crashes = Diagnostics.previousCrashes(context).joinToString("\n\n") {
        "── ${it.name} ──\n${it.readText()}"
    }
    val text = buildString {
        append("══ sync scorecard ══\n")
        append(scorecard)
        append("\n\n══ session log ══\n")
        append(Diagnostics.transcript())
        if (crashes.isNotEmpty()) {
            append("\n\n══ previous crashes ══\n")
            append(crashes)
        }
    }
    copyText(context, "open oura diagnostics", text)
}
