package dev.roost.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Sent callback for MMS. Wired in Step 4. */
class MmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
