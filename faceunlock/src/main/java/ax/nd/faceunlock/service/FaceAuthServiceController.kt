package ax.nd.faceunlock.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import ax.nd.faceunlock.pref.Prefs
import ax.nd.faceunlock.stub.biometrics.BiometricFaceConstants
import ax.nd.faceunlock.stub.face.FaceManager
import com.android.internal.util.custom.faceunlock.IFaceService
import com.android.internal.util.custom.faceunlock.IFaceServiceReceiver
import java.util.concurrent.atomic.AtomicLong

interface FaceAuthServiceCallbacks {
    fun onAuthed()
    fun onError(errId: Int, message: String)
}

class FaceAuthServiceController(
    private val context: Context,
    private val prefs: Prefs,
    private val cb: FaceAuthServiceCallbacks
) {
    private val sessionCounter = AtomicLong(0L)
    @Volatile private var activeSessionId: Long = 0L
    @Volatile private var serviceBound = false
    @Volatile private var authBinder: IFaceService? = null

    private fun createCallback(sessionId: Long): IFaceServiceReceiver.Stub {
        return object : IFaceServiceReceiver.Stub() {
            @Throws(RemoteException::class)
            override fun onEnrollResult(faceId: Int, userId: Int, remaining: Int) {
            }

            @Throws(RemoteException::class)
            override fun onAuthenticated(faceId: Int, userId: Int, token: ByteArray?) {
                if (sessionId != activeSessionId) {
                    Log.d(TAG, "Ignoring stale onAuthenticated for session $sessionId (active=$activeSessionId)")
                    return
                }
                if (userId == -1) {
                    // Timeout without match: do NOT permanently lock out just for checking notifications!
                    stopInternal(cancel = false, invalidateSession = true)
                    cb.onError(
                        BiometricFaceConstants.FACE_ERROR_TIMEOUT,
                        FaceManager.getErrorString(context, BiometricFaceConstants.FACE_ERROR_TIMEOUT, 0)
                    )
                } else {
                    Log.d(TAG, "Authentication OK: $faceId, $userId")
                    prefs.failedUnlockAttempts.set(0)
                    stopInternal(cancel = false, invalidateSession = true)
                    cb.onAuthed()
                }
            }

            @Throws(RemoteException::class)
            override fun onError(error: Int, vendorCode: Int) {
                if (sessionId != activeSessionId) {
                    Log.d(TAG, "Ignoring stale onError($error) for session $sessionId (active=$activeSessionId)")
                    return
                }
                val clientErrId = FaceManager.calcClientMsgId(error, vendorCode)
                val message = FaceManager.getErrorString(context, error, vendorCode)
                Log.d(TAG, "Callback onError: $clientErrId, $error, $vendorCode, $message")
                stopInternal(cancel = false, invalidateSession = true)
                cb.onError(clientErrId, message)
            }

            @Throws(RemoteException::class)
            override fun onRemoved(faceIds: IntArray, userId: Int) {
            }

            @Throws(RemoteException::class)
            override fun onEnumerate(faceIds: IntArray, userId: Int) {
            }
        }
    }

    private val faceAuthConn: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(componentName: ComponentName, iBinder: IBinder) {
            val currentSession = activeSessionId
            if (!serviceBound || currentSession == 0L) {
                // Service connected AFTER stop() already ran — unbind cleanly and do NOT start auth!
                try {
                    context.unbindService(this)
                } catch (_: Exception) {
                }
                return
            }
            val binder = IFaceService.Stub.asInterface(iBinder) ?: return
            authBinder = binder
            val callback = createCallback(currentSession)
            try {
                binder.setCallback(callback)
                binder.authenticate(0)
            } catch (e: RemoteException) {
                Log.e(TAG, "Auth start error!", e)
                callback.onError(BiometricFaceConstants.FACE_ERROR_UNKNOWN, 0)
            }
        }

        override fun onServiceDisconnected(componentName: ComponentName) {
            authBinder = null
            serviceBound = false
        }
    }

    @Synchronized
    fun start() {
        if (prefs.failedUnlockAttempts.get() >= 5) {
            cb.onError(
                BiometricFaceConstants.FACE_ERROR_LOCKOUT_PERMANENT,
                FaceManager.getErrorString(context, BiometricFaceConstants.FACE_ERROR_LOCKOUT_PERMANENT, 0)
            )
            return
        }
        // Always start a clean session token so late callbacks from previous sessions can never kill this one
        val newSession = sessionCounter.incrementAndGet()
        activeSessionId = newSession

        if (serviceBound && authBinder != null) {
            val callback = createCallback(newSession)
            try {
                authBinder?.setCallback(callback)
                authBinder?.authenticate(0)
                return
            } catch (e: RemoteException) {
                Log.w(TAG, "Existing binder stale, rebinding...", e)
                stopInternal(cancel = false, invalidateSession = false)
            }
        }

        serviceBound = true
        val ok = context.bindService(
            Intent(context, FaceAuthService::class.java),
            faceAuthConn,
            Context.BIND_AUTO_CREATE
        )
        if (!ok) {
            serviceBound = false
            activeSessionId = 0L
            cb.onError(
                BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE,
                FaceManager.getErrorString(context, BiometricFaceConstants.FACE_ERROR_HW_UNAVAILABLE, 0)
            )
        }
    }

    @Synchronized
    fun stop() {
        stopInternal(cancel = true, invalidateSession = true)
    }

    @Synchronized
    private fun stopInternal(cancel: Boolean, invalidateSession: Boolean) {
        if (invalidateSession) {
            activeSessionId = 0L
        }
        if (serviceBound) {
            serviceBound = false
            val binder = authBinder
            authBinder = null
            if (cancel && binder != null) {
                try {
                    binder.cancel()
                } catch (e: RemoteException) {
                    Log.e(TAG, "Failed to cancel face auth!", e)
                }
            }
            try {
                context.unbindService(faceAuthConn)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    companion object {
        private const val TAG = "FaceAuthServiceController"
    }
}