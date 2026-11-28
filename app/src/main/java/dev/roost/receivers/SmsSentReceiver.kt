package dev.roost.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Sent/delivered callbacks for SMS. Wired in Step 3. */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
