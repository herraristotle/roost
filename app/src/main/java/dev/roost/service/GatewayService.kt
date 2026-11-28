package dev.roost.service

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Hosts the on-device API server. dataSync at targetSdk 33 (ADR-0006):
 * no six-hour cap, boot-startable. Step 2 starts the Ktor engine here.
 */
class GatewayService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
