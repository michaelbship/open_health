package md.thomas.openoura

import android.app.Application
import md.thomas.openoura.ble.BondMonitor
import md.thomas.openoura.ble.CompanionSyncManager
import md.thomas.openoura.ble.SyncScheduler
import md.thomas.openoura.diag.Diagnostics

class OpenOuraApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Diagnostics.bootstrap(this)
        BondMonitor.register(this)
        // Register the recurring 3-hour background sync (UPDATE migrates existing 6-hour
        // installs on launch). App-start and manual syncs are enqueued on demand elsewhere;
        // this is the only autonomous one.
        SyncScheduler.schedulePeriodic(this)
        CompanionSyncManager.ensureObservingPresence(this)
        Diagnostics.log(
            "cdm",
            "companion association active=${CompanionSyncManager.hasActiveAssociation(this)}",
        )
    }
}
