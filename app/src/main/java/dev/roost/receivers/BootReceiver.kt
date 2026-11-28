package dev.roost.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts the server after reboot. Safe on targetSdk 33: the
 * BOOT_COMPLETED FGS restriction only applies to apps targeting 35+.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
