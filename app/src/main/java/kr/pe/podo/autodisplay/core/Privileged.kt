package kr.pe.podo.autodisplay.core

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kr.pe.podo.autodisplay.BuildConfig
import kr.pe.podo.autodisplay.shell.DisplayUserService
import rikka.shizuku.Shizuku

/** Shizuku 권한 확인 + UserService 바인딩 관리 */
object Privileged {
    private const val TAG = "AutoDisplay.Priv"
    private const val REQUEST_CODE = 1001

    @Volatile
    var client: DisplayServiceClient? = null
        private set

    /** UI 갱신용 (메인 스레드에서 호출됨) */
    var listener: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private var binding = false

    private val args by lazy {
        Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, DisplayUserService::class.java.name))
            .daemon(false)               // 앱 프로세스가 죽으면 같이 정리 (디스플레이도 해제됨)
            .processNameSuffix("display")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            binding = false
            if (binder != null && binder.pingBinder()) {
                client = DisplayServiceClient(binder)
                runCatching {
                    binder.linkToDeath({
                        Log.w(TAG, "user service died")
                        client = null
                        notifyChanged()
                    }, 0)
                }
                Log.i(TAG, "user service connected")
            }
            synchronized(lock) { lock.notifyAll() }
            notifyChanged()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binding = false
            client = null
            notifyChanged()
        }
    }

    fun init() {
        Shizuku.addBinderReceivedListenerSticky {
            if (hasPermission()) bind()
            notifyChanged()
        }
        Shizuku.addBinderDeadListener {
            client = null
            binding = false
            notifyChanged()
        }
        Shizuku.addRequestPermissionResultListener { code, result ->
            if (code == REQUEST_CODE && result == PackageManager.PERMISSION_GRANTED) bind()
            notifyChanged()
        }
    }

    fun shizukuRunning(): Boolean = Shizuku.pingBinder()

    fun hasPermission(): Boolean =
        shizukuRunning() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

    fun requestPermission() {
        if (shizukuRunning() && !hasPermission()) Shizuku.requestPermission(REQUEST_CODE)
    }

    fun bind() {
        main.post {
            if (client?.isAlive == true || binding || !hasPermission()) return@post
            binding = true
            try {
                Shizuku.bindUserService(args, connection)
            } catch (t: Throwable) {
                binding = false
                Log.e(TAG, "bindUserService failed", t)
            }
        }
    }

    /** 워커 스레드에서 호출. 연결될 때까지 최대 timeoutMs 대기 */
    fun awaitClient(timeoutMs: Long): DisplayServiceClient? {
        client?.takeIf { it.isAlive }?.let { return it }
        check(Looper.myLooper() != Looper.getMainLooper()) { "메인 스레드에서 대기하면 안 됩니다" }
        bind()
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        synchronized(lock) {
            while (client?.isAlive != true) {
                val left = deadline - SystemClock.uptimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
        }
        return client
    }

    private fun notifyChanged() {
        main.post { listener?.invoke() }
    }
}
