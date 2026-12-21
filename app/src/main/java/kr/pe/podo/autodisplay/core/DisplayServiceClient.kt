package kr.pe.podo.autodisplay.core

import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import android.view.Surface
import kr.pe.podo.autodisplay.shell.Proto

/** 앱 프로세스 쪽 Binder 프록시. [kr.pe.podo.autodisplay.shell.DisplayUserService] 와 짝. */
class DisplayServiceClient(val binder: IBinder) {

    val isAlive: Boolean get() = binder.isBinderAlive

    fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int =
        call(Proto.CREATE, {
            it.writeInt(1)
            surface.writeToParcel(it, 0)
            it.writeInt(width); it.writeInt(height); it.writeInt(dpi)
            // 이 프로세스가 죽으면 서비스가 디스플레이를 정리하도록 생존 토큰을 넘긴다
            it.writeStrongBinder(clientToken)
        }) { it.readInt() }

    fun resizeDisplay(width: Int, height: Int, dpi: Int) =
        call(Proto.RESIZE, { it.writeInt(width); it.writeInt(height); it.writeInt(dpi) }) {}

    fun setSurface(surface: Surface?) =
        call(Proto.SET_SURFACE, {
            if (surface == null) it.writeInt(0) else { it.writeInt(1); surface.writeToParcel(it, 0) }
        }) {}

    fun releaseDisplay() = call(Proto.RELEASE, {}) {}

    fun launchApp(component: String, forceStop: Boolean, resizable: Boolean = false): String =
        call(Proto.LAUNCH, {
            it.writeString(component); it.writeInt(if (forceStop) 1 else 0); it.writeInt(if (resizable) 1 else 0)
        }) {
            it.readString().orEmpty()
        }

    fun displayId(): Int = call(Proto.DISPLAY_ID, {}) { it.readInt() }

    fun taskCount(): Int = call(Proto.TASK_COUNT, {}) { it.readInt() }

    /** 패키지 소리를 내비 안내 채널로 보낸다 (null 이면 끔). 실패하면 오류 메시지 */
    fun redirectAudio(pkg: String?): String? =
        call(Proto.AUDIO_REDIRECT, { it.writeString(pkg.orEmpty()) }) { it.readString() }?.takeIf { it.isNotEmpty() }

    /** oneway: 같은 binder 로의 oneway 호출은 순서가 보장된다 */
    fun injectMotion(action: Int, downTime: Long, eventTime: Long, ids: IntArray, coords: FloatArray) =
        post(Proto.INJECT_MOTION) {
            it.writeInt(action); it.writeLong(downTime); it.writeLong(eventTime)
            it.writeIntArray(ids); it.writeFloatArray(coords)
        }

    fun injectKey(keyCode: Int) = post(Proto.INJECT_KEY) { it.writeInt(keyCode) }

    private fun <T> call(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(Proto.DESCRIPTOR)
            write(data)
            binder.transact(code, data, reply, 0)
            reply.readException()
            return read(reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun post(code: Int, write: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(Proto.DESCRIPTOR)
            write(data)
            binder.transact(code, data, null, IBinder.FLAG_ONEWAY)
        } catch (e: RemoteException) {
            Log.w("AutoDisplay", "oneway $code failed", e)
        } finally {
            data.recycle()
        }
    }

    private companion object {
        val clientToken = android.os.Binder()
    }
}
