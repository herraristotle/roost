package dev.roost.service

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Required to be eligible for the SMS role (component 4 of 5).
 * Android binds this for "quick reply" from notifications. Step 3 implements it.
 */
class RespondViaMessageService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
