package md.thomas.openoura.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import md.thomas.openoura.diag.Diagnostics.log
import md.thomas.openoura.store.Prefs
import md.thomas.openoura.store.RingKeyStore
import java.util.Locale

/**
 * Manages Android's [CompanionDeviceManager] association and BLE presence observation
 * (API 31+). Associating the ring once lets the OS wake our [RingCompanionDeviceService]
 * when the ring enters BLE range and grants the background foreground-service exemption
 * (`REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`) so overnight syncs
 * aren't deferred by Doze or killed by Android 12+ FGS restrictions.
 */
object CompanionSyncManager {

    /** Avoid hammering the ring while it sits on its charger advertising continuously. */
    const val PRESENCE_COOLDOWN_MS = 45L * 60 * 1000

    sealed interface PresenceDecision {
        data object SyncNow : PresenceDecision
        data class Defer(val delayMs: Long) : PresenceDecision
        data object Ignore : PresenceDecision
    }

    /**
     * Pure cooldown/resume policy for presence appearance callbacks, kept free of Android
     * APIs so it can be verified directly in JVM unit tests.
     */
    internal fun evaluatePresenceDecision(
        hasRingKey: Boolean,
        nowMs: Long,
        lastSuccessfulSyncAtMs: Long?,
        hasIncompleteSync: Boolean,
    ): PresenceDecision {
        if (!hasRingKey) return PresenceDecision.Ignore
        if (hasIncompleteSync || lastSuccessfulSyncAtMs == null || lastSuccessfulSyncAtMs <= 0L) {
            return PresenceDecision.SyncNow
        }
        val elapsed = (nowMs - lastSuccessfulSyncAtMs).coerceAtLeast(0L)
        return if (elapsed >= PRESENCE_COOLDOWN_MS) {
            PresenceDecision.SyncNow
        } else {
            PresenceDecision.Defer(PRESENCE_COOLDOWN_MS - elapsed)
        }
    }

    fun isSupported(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

    fun associatedAddresses(context: Context): List<String> {
        if (!isSupported(context)) return emptyList()
        return try {
            val cdm = context.getSystemService(CompanionDeviceManager::class.java)
                ?: return emptyList()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.mapNotNull {
                    it.deviceMacAddress?.toString()?.uppercase(Locale.US)
                }
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.map { it.uppercase(Locale.US) }
            }
        } catch (e: SecurityException) {
            log("cdm", "associatedAddresses security error: ${e.message}")
            emptyList()
        } catch (e: Exception) {
            log("cdm", "associatedAddresses failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * True when at least one CDM association exists (and, if a bonded ring is currently
     * visible to Bluetooth, matches that ring's MAC case-insensitively).
     */
    fun hasActiveAssociation(context: Context): Boolean {
        val addresses = associatedAddresses(context)
        if (addresses.isEmpty()) return false
        val bondedMac = BleTransport.bondedRingAddress(context) ?: return true
        return addresses.any { it.equals(bondedMac, ignoreCase = true) }
    }

    /** Idempotently register presence observation for every current CDM association. */
    @SuppressLint("MissingPermission")
    fun ensureObservingPresence(context: Context) {
        if (!isSupported(context)) return
        val cdm = try {
            context.getSystemService(CompanionDeviceManager::class.java)
        } catch (_: Exception) {
            null
        } ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val associations = try {
                cdm.myAssociations
            } catch (e: Exception) {
                log("cdm", "myAssociations failed: ${e.message}")
                return
            }
            if (associations.isEmpty()) return
            for (assoc in associations) {
                val mac = assoc.deviceMacAddress?.toString()?.uppercase(Locale.US) ?: "id:${assoc.id}"
                runCatching {
                    val request = ObservingDevicePresenceRequest.Builder()
                        .setAssociationId(assoc.id)
                        .build()
                    cdm.startObservingDevicePresence(request)
                }.onSuccess {
                    log("cdm", "observing presence (API 36+) for assoc id=${assoc.id} mac=$mac")
                }.onFailure { e ->
                    log("cdm", "startObservingDevicePresence(id=${assoc.id}) failed: ${e.message}")
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val addresses = associatedAddresses(context)
            if (addresses.isEmpty()) return
            for (address in addresses) {
                runCatching {
                    @Suppress("DEPRECATION")
                    cdm.startObservingDevicePresence(address)
                }.onSuccess {
                    log("cdm", "observing presence (API ${Build.VERSION.SDK_INT}) for mac=$address")
                }.onFailure { e ->
                    log("cdm", "startObservingDevicePresence($address) failed: ${e.message}")
                }
            }
        }
    }

    fun requestAssociation(
        context: Context,
        onChooserReady: (IntentSender) -> Unit,
        onAssociated: (String?) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        if (!isSupported(context)) {
            onFailure("Companion Device Manager is not supported on this device")
            return
        }
        val cdm = try {
            context.getSystemService(CompanionDeviceManager::class.java)
        } catch (e: Exception) {
            onFailure(e.message ?: "CompanionDeviceManager unavailable")
            return
        }
        if (cdm == null) {
            onFailure("CompanionDeviceManager unavailable")
            return
        }

        val bondedMac = BleTransport.bondedRingAddress(context)
        val scanFilter = if (bondedMac != null && BluetoothAdapter.checkBluetoothAddress(bondedMac)) {
            log("cdm", "requestAssociation filtering by bonded MAC $bondedMac")
            ScanFilter.Builder().setDeviceAddress(bondedMac).build()
        } else {
            log("cdm", "requestAssociation filtering by Oura service UUID ${RingUuid.service}")
            ScanFilter.Builder().setServiceUuid(ParcelUuid(RingUuid.service)).build()
        }

        val deviceFilter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(scanFilter)
            .build()

        val request = AssociationRequest.Builder()
            .addDeviceFilter(deviceFilter)
            .setSingleDevice(true)
            .build()

        val appContext = context.applicationContext
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                associateApi33(appContext, cdm, request, onChooserReady, onAssociated, onFailure)
            } else {
                associateLegacy(cdm, request, onChooserReady, onFailure)
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            log("cdm", "associate() threw: $msg")
            onFailure(msg)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun associateApi33(
        appContext: Context,
        cdm: CompanionDeviceManager,
        request: AssociationRequest,
        onChooserReady: (IntentSender) -> Unit,
        onAssociated: (String?) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        cdm.associate(
            request,
            ContextCompat.getMainExecutor(appContext),
            object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) {
                    log("cdm", "association pending — launching system chooser")
                    onChooserReady(intentSender)
                }

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    val mac = associationInfo.deviceMacAddress?.toString()?.uppercase(Locale.US)
                    log("cdm", "association created: id=${associationInfo.id} mac=$mac")
                    ensureObservingPresence(appContext)
                    onAssociated(mac)
                }

                override fun onFailure(error: CharSequence?) {
                    val msg = error?.toString()?.ifBlank { "association failed" } ?: "association failed"
                    log("cdm", "association failed: $msg")
                    onFailure(msg)
                }
            },
        )
    }

    private fun associateLegacy(
        cdm: CompanionDeviceManager,
        request: AssociationRequest,
        onChooserReady: (IntentSender) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        @Suppress("DEPRECATION")
        cdm.associate(
            request,
            object : CompanionDeviceManager.Callback() {
                @Deprecated("Pre-API-33 callback", ReplaceWith(""))
                @Suppress("DEPRECATION")
                override fun onDeviceFound(chooserLauncher: IntentSender) {
                    log("cdm", "device found (legacy) — launching system chooser")
                    onChooserReady(chooserLauncher)
                }

                override fun onFailure(error: CharSequence?) {
                    val msg = error?.toString()?.ifBlank { "association failed" } ?: "association failed"
                    log("cdm", "association failed: $msg")
                    onFailure(msg)
                }
            },
            null,
        )
    }

    /**
     * Called when the CDM chooser Activity returns `RESULT_OK`. On API 31–32
     * `onAssociationCreated` does not exist, so presence observation must be started here;
     * on API 33+ this is idempotent and keeps UI status consistent regardless of callback order.
     */
    fun onAssociationActivityResult(context: Context): Boolean {
        val appContext = context.applicationContext
        ensureObservingPresence(appContext)
        return hasActiveAssociation(appContext)
    }

    fun onRingAppeared(context: Context, address: String) {
        val appContext = context.applicationContext
        log("cdm", "ring appeared: $address")
        val hasKey = runCatching { RingKeyStore.load(appContext) != null }.getOrDefault(false)
        val prefs = Prefs.of(appContext)
        val lastSuccess = prefs.getLong(Prefs.LAST_SUCCESSFUL_SYNC_AT, 0L).takeIf { it > 0L }
        val incomplete = prefs.getBoolean(Prefs.SYNC_INCOMPLETE, false)
        when (
            val decision = evaluatePresenceDecision(
                hasRingKey = hasKey,
                nowMs = System.currentTimeMillis(),
                lastSuccessfulSyncAtMs = lastSuccess,
                hasIncompleteSync = incomplete,
            )
        ) {
            PresenceDecision.SyncNow -> {
                log("cdm", "triggering presence sync now")
                SyncScheduler.syncFromPresence(appContext)
            }
            is PresenceDecision.Defer -> {
                log("cdm", "inside cooldown — scheduling follow-up sync in ${decision.delayMs / 60_000}m")
                SyncScheduler.schedulePresenceFollowUp(appContext, decision.delayMs)
            }
            PresenceDecision.Ignore -> {
                log("cdm", "ignoring appearance (no ring key stored)")
            }
        }
    }

    fun onRingDisappeared(address: String) {
        log("cdm", "ring disappeared: $address")
    }
}
