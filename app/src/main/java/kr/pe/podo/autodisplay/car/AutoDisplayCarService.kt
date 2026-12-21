package kr.pe.podo.autodisplay.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

/** Android Auto 진입점. 사이드로드 전용이라 호스트 검증은 하지 않는다. */
class AutoDisplayCarService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session = object : Session() {
        // 실행 중이면 가상 디스플레이, 아니면 즐겨찾기/최근 그리드를 한 화면에서 보여 준다
        override fun onCreateScreen(intent: Intent): Screen = DisplayScreen(carContext)
    }
}
