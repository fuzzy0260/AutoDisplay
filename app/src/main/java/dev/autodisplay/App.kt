package dev.autodisplay

import android.app.Application
import dev.autodisplay.core.Privileged

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Privileged.init()
    }
}
