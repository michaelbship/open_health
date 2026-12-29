package md.thomas.openoura.ble

import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import androidx.annotation.RequiresApi
import md.thomas.openoura.diag.Diagnostics.log
import java.util.Locale

/**
 * Bound by the Android OS (API 31+) whenever an associated Oura ring enters BLE range or
 * connects. Delegates to [CompanionSyncManager], which triggers a presence sync or schedules
 * a deferred follow-up sync after the cooldown window.
 */
@RequiresApi(Build.VERSION_CODES.S)
class RingCompanionDeviceService : CompanionDeviceService() {

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
        val address = resolveAssociationAddress(event.associationId)
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED,
            DevicePresenceEvent.EVENT_BT_CONNECTED -> {
                CompanionSyncManager.onRingAppeared(applicationContext, address)
            }
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED -> {
                CompanionSyncManager.onRingDisappeared(address)
            }
            else -> {
                log("cdm", "presence event=${event.event} for $address")
            }
        }
    }

    @Deprecated("Pre-API-36 callback", ReplaceWith(""))
    @Suppress("DEPRECATION")
    override fun onDeviceAppeared(address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) return
        CompanionSyncManager.onRingAppeared(applicationContext, address)
    }

    @Deprecated("Pre-API-36 callback", ReplaceWith(""))
    @Suppress("DEPRECATION")
    override fun onDeviceDisappeared(address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) return
        CompanionSyncManager.onRingDisappeared(address)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun resolveAssociationAddress(associationId: Int): String {
        val mac = try {
            val cdm = getSystemService(CompanionDeviceManager::class.java)
            cdm?.myAssociations
                ?.firstOrNull { it.id == associationId }
                ?.deviceMacAddress
                ?.toString()
                ?.uppercase(Locale.US)
        } catch (_: Exception) {
            null
        }
        return mac ?: "assoc:$associationId"
    }
}
