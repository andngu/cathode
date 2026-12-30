package dev.cathode.bridge

import android.app.Application
import dev.cathode.bridge.launcher.LauncherFeedStore

class CathodeBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LauncherFeedStore.init(filesDir)
    }
}
