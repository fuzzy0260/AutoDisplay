package kr.pe.podo.autodisplay.shell

import android.content.Context
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Build
import android.util.Log
import android.view.Surface
import java.util.concurrent.Executor

/**
 * VirtualDeviceManager 로 "가상 기기"를 만들고 그 기기의 디스플레이로 VirtualDisplay 를 만든다.
 *
 * 일반 VirtualDisplay 는 FLAG_OWN_DISPLAY_GROUP 을 줘도 일부 기기(삼성 Android 16)에서 폰 화면과 같은
 * 기본 디스플레이 그룹에 들어가서, 폰 화면이 꺼지면 같이 절전(DOZE_SUSPEND)되고 앱이 그리기를 멈춘다.
 * 가상 기기의 디스플레이는 그 기기 전용 그룹에 들어가서 폰 화면과 따로 켜져 있다 (Android Auto 도 같은 방식).
 *
 * 가상 기기는 CompanionDeviceManager 연결(association)이 있어야 만들 수 있어서, shell 패키지 이름으로
 * 가짜 연결을 하나 만들어 재사용한다. 전부 hidden/System API 라 리플렉션으로 부른다.
 */
class DeviceDisplay(private val context: Context, private val exec: (Array<String>) -> String) {
    private var device: Any? = null

    /** 실패하면 null (호출하는 쪽에서 일반 VirtualDisplay 로 대신 만든다) */
    fun create(name: String, w: Int, h: Int, dpi: Int, surface: Surface, flags: Int): VirtualDisplay? {
        if (Build.VERSION.SDK_INT < 34) return null
        return try {
            val dev = device ?: newDevice().also { device = it }
            val config = VirtualDisplayConfig.Builder(name, w, h, dpi)
                .setFlags(flags)
                .setSurface(surface)
                .build()
            val m = dev.javaClass.getMethod(
                "createVirtualDisplay", VirtualDisplayConfig::class.java,
                Executor::class.java, VirtualDisplay.Callback::class.java,
            )
            m.invoke(dev, config, null, null) as VirtualDisplay?
        } catch (t: Throwable) {
            Log.w(TAG, "device display failed: ${t.cause ?: t}")
            close()
            null
        }
    }

    fun close() {
        val d = device ?: return
        device = null
        runCatching { d.javaClass.getMethod("close").invoke(d) }
            .onFailure { Log.w(TAG, "virtual device close failed: $it") }
    }

    private fun newDevice(): Any {
        val assoc = associationId()
        val vdmCls = Class.forName("android.companion.virtual.VirtualDeviceManager")
        // getSystemService 는 시스템 Context 로 만들어져 호출 패키지가 shell 이 아니게 되므로 직접 만든다
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "virtualdevice") ?: error("virtualdevice 서비스 없음")
        val iCls = Class.forName("android.companion.virtual.IVirtualDeviceManager")
        val svc = Class.forName("android.companion.virtual.IVirtualDeviceManager\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        val vdm = vdmCls.getConstructor(iCls, Context::class.java).newInstance(svc, context)

        val pCls = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val b = Class.forName("android.companion.virtual.VirtualDeviceParams\$Builder").getConstructor().newInstance()
        // 잠금 화면 때문에 앱이 멈추지 않게 (ADD_ALWAYS_UNLOCKED_DISPLAY 필요, shell 에 있음)
        runCatching { b.javaClass.getMethod("setLockState", Int::class.javaPrimitiveType).invoke(b, LOCK_STATE_ALWAYS_UNLOCKED) }
        runCatching { b.javaClass.getMethod("setName", String::class.java).invoke(b, "AutoDisplay") }
        val params = b.javaClass.getMethod("build").invoke(b)

        val dev = vdmCls.getMethod("createVirtualDevice", Int::class.javaPrimitiveType, pCls).invoke(vdm, assoc, params)
            ?: error("createVirtualDevice 가 null")
        Log.i(TAG, "virtual device created (association $assoc)")
        return dev
    }

    /** shell 패키지의 연결 id. 없으면 cmd companiondevice 로 만든다 */
    private fun associationId(): Int {
        findAssociation()?.let { return it }
        val out = exec(arrayOf("/system/bin/cmd", "companiondevice", "associate", "0", context.packageName, MAC, PROFILE))
        Log.i(TAG, "associate: ${out.trim()}")
        return findAssociation() ?: error("연결 생성 실패: ${out.trim()}")
    }

    /** cmd companiondevice list 의 "id | 패키지 | MAC" 줄에서 찾는다 (getMyAssociations 는 shell 에서 비어 있음) */
    private fun findAssociation(): Int? {
        val out = exec(arrayOf("/system/bin/cmd", "companiondevice", "list", "0"))
        return out.lineSequence()
            .map { line -> line.split('|').map { it.trim() } }
            .firstOrNull { it.size >= 3 && it[1] == context.packageName && it[2].equals(MAC, ignoreCase = true) }
            ?.get(0)?.toIntOrNull()
    }

    private companion object {
        const val TAG = "AutoDisplay.Shell"
        const val LOCK_STATE_ALWAYS_UNLOCKED = 1
        /** 실제 기기가 아닌 연결 표시용 주소 (로컬 관리 비트가 켜진 MAC) */
        const val MAC = "02:a0:d1:5b:00:01"
        const val PROFILE = "android.app.role.COMPANION_DEVICE_APP_STREAMING"
    }
}
