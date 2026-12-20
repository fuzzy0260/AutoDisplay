package dev.autodisplay.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import dev.autodisplay.core.DisplaySession

/** Android Auto 진입점. 사이드로드 전용이라 호스트 검증은 하지 않는다. */
class AutoDisplayCarService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen {
            // 실행 중이 아니면 앱 선택부터. 실행 중이면 바로 화면을 보이고, 그 아래에 선택 화면을 깔아 둔다.
            if (!DisplaySession.isRunning) return AppPickerScreen(carContext)
            carContext.getCarService(ScreenManager::class.java).push(AppPickerScreen(carContext))
            return DisplayScreen(carContext, launch = false)
        }
    }
}
