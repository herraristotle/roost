package dev.roost.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives incoming SMS. Only delivered to the default SMS app.
 * Step 3 wires this to the domain layer; it is a no-op for now so the
 * manifest is role-eligible from the first commit.
 */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
