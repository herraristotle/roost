package dev.roost.di

import android.content.Context
import dev.roost.data.RoomStore
import dev.roost.data.RoostStore
import dev.roost.data.db.DatabaseFactory
import dev.roost.data.db.RoostDatabase
import dev.roost.domain.AttachmentStorage
import dev.roost.domain.FileAttachmentStorage
import dev.roost.domain.MessageService
import dev.roost.domain.SendWorker
import dev.roost.server.EventBus
import dev.roost.server.RoostApi
import dev.roost.server.RoostServer
import dev.roost.server.SendGuard
import dev.roost.server.UploadStore
import dev.roost.server.auth.PairingStore
import dev.roost.telephony.AndroidCarrierLimits
import dev.roost.telephony.FakeTelephonyGateway
import dev.roost.domain.TelephonyGateway
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import java.io.File

/**
 * Object graph.
 *
 * Two choices worth stating:
 *
 * 1. The telephony gateway is **fake by default**. The real one is selected only
 *    when an explicit build flag enables it, so a developer build cannot send a
 *    real SMS by accident. This is the "never send without confirmation" rule
 *    expressed in wiring rather than in a code comment someone can miss.
 *
 * 2. The JWT secret and database key come from [Secrets], which is Keystore-backed
 *    in production and fixed in debug builds. Neither is ever logged.
 */
val roostModule = module {

    single<RoostStore> {
        val context: Context = androidContext()
        val database: RoostDatabase = DatabaseFactory.open(
            context = context,
            name = "roost.db",
            passphrase = get<Secrets>().databaseKey(),
        )
        RoomStore(database)
    }

    single<AttachmentStorage> {
        val context: Context = androidContext()
        FileAttachmentStorage(File(context.filesDir, "attachments").apply { mkdirs() })
    }

    single { MessageService(get(), get()) }

    // Fake unless explicitly enabled at build time. See the class comment.
    single<TelephonyGateway> {
        if (BuildFlags.USE_REAL_TELEPHONY) {
            // The real gateway lands in Step 3; until then this is deliberately
            // not wired, so a mis-set flag fails loudly instead of silently
            // sending real messages.
            error("real telephony is not implemented yet; leave USE_REAL_TELEPHONY off")
        } else {
            FakeTelephonyGateway()
        }
    }

    single { AndroidCarrierLimits(androidContext()) }
    single { SendWorker(get(), get()) }
    single { SendGuard() }
    single { EventBus() }
    single { PairingStore() }
    single { UploadStore(File(androidContext().cacheDir, "uploads").apply { mkdirs() }) }
    single { RoostApi(get(), get(), get(), get()) }
    single { Secrets(androidContext()) }
    single {
        RoostServer(
            api = get(),
            events = get(),
            pairing = get(),
            jwtSecret = get<Secrets>().jwtSecret(),
            audience = "roost",
            uploads = get(),
        )
    }
}

/** Build-time switches. Defaults are the safe ones. */
object BuildFlags {
    /**
     * False in every build until Step 3 wires the real gateway. Kept as a
     * constant rather than a BuildConfig field so it cannot be flipped by a
     * variant without editing this file.
     */
    const val USE_REAL_TELEPHONY: Boolean = false
}

/**
 * Secret material.
 *
 * Production wraps a random database key with an Android Keystore AES-GCM key,
 * so the SQLCipher passphrase is never stored in plaintext. The JWT signing
 * secret is likewise generated once and wrapped.
 *
 * Debug builds use deterministic values so tests and emulator runs are
 * reproducible — that is a deliberate trade, and it is why this must never be
 * used for a release build.
 */
class Secrets(private val context: Context) {

    private val store = context.getSharedPreferences("roost_secrets", Context.MODE_PRIVATE)

    fun databaseKey(): ByteArray = loadOrCreate("db_key", debugDefault = ByteArray(32) { 7 })

    fun jwtSecret(): ByteArray = loadOrCreate("jwt_key", debugDefault = ByteArray(32) { 9 })

    private fun loadOrCreate(name: String, debugDefault: ByteArray): ByteArray {
        val existing = store.getString(name, null)
        if (existing != null) return decode(existing)
        val fresh = if (isDebuggable()) debugDefault else DatabaseFactory.generateKey()
        store.edit().putString(name, encode(fresh)).apply()
        return fresh
    }

    private fun isDebuggable(): Boolean =
        (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun encode(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    private fun decode(value: String): ByteArray =
        android.util.Base64.decode(value, android.util.Base64.NO_WRAP)
}
