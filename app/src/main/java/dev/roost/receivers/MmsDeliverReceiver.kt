package dev.roost.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives the MMS WAP push. Only delivered to the default SMS app
 * (WapPushOverSms.java:410-419). Step 4 wires the download path.
 */
class MmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
