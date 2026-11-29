package dev.roost.service

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * One of the four components required to be eligible for the SMS role
 * (see docs/01-mms-reuse-study.md §3.1: four, not five).
 * Android binds this for "quick reply" from notifications. Step 3 implements it.
 */
class RespondViaMessageService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
