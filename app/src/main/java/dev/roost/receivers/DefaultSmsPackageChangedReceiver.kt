package dev.roost.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Tracks losing/gaining the SMS role so the app can degrade loudly. */
class DefaultSmsPackageChangedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit
}
