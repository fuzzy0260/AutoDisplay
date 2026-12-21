package kr.pe.podo.autodisplay

import android.app.Application
import kr.pe.podo.autodisplay.core.Privileged

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Privileged.init()
    }
}
