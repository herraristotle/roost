package dev.roost

import android.app.Application
import dev.roost.di.roostModule
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin

class RoostApp : Application() {

    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidLogger()
            androidContext(this@RoostApp)
            modules(roostModule)
        }
    }
}
