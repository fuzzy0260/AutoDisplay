package kr.pe.podo.autodisplay.shell

/**
 * 앱 프로세스 <-> Shizuku UserService(shell uid) 사이의 Binder 프로토콜.
 * AIDL 대신 직접 Parcel 을 쓴다 (Surface 를 넘기기 위한 aidl 선언 문제를 피하려고).
 */
object Proto {
    const val DESCRIPTOR = "kr.pe.podo.autodisplay.IDisplayService"

    const val CREATE = 1         // (Surface, w, h, dpi) -> displayId
    const val RESIZE = 2         // (w, h, dpi)
    const val SET_SURFACE = 3    // (Surface?)
    const val RELEASE = 4        // ()
    const val LAUNCH = 5         // (component, forceStop, resizable) -> am 출력
    const val INJECT_MOTION = 6  // oneway (action, downTime, eventTime, ids[], coords[])
    const val INJECT_KEY = 7     // oneway (keyCode)
    const val DISPLAY_ID = 8     // () -> displayId
    const val TASK_COUNT = 9     // () -> 디스플레이 위 루트 태스크 수 (-1: 알 수 없음)
    const val AUDIO_REDIRECT = 10 // (package, 빈 문자열이면 끔) -> 오류 메시지 (빈 문자열: 성공)

    const val FIRST = CREATE
    const val LAST = AUDIO_REDIRECT

    /** Shizuku 서버가 UserService 를 끝낼 때 보내는 트랜잭션 코드 */
    const val SHIZUKU_DESTROY = 16777114
}
