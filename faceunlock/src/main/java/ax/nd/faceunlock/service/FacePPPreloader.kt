package ax.nd.faceunlock.service

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.util.Log
import ax.nd.faceunlock.FaceApplication
import ax.nd.faceunlock.LibManager
import ax.nd.faceunlock.util.Util
import ax.nd.faceunlock.vendor.FacePPImpl

/**
 * Keeps a single warm FacePPImpl instance preloaded in the background without leaking HandlerThreads.
 */
class FacePPPreloader(private val context: Context) {
    private var queuedInstance: PreloadedInstance? = null

    init {
        if (shouldPreload()) {
            queuedInstance = preloadNextInstance(context)
        }
    }

    @Synchronized
    fun obtain(): PreloadedInstance {
        queuedInstance?.let {
            queuedInstance = null
            return it
        }
        Log.d(TAG, "FacePP is not preloaded! Loading a new one from scratch...")
        return preloadNextInstance(context)
    }

    @Synchronized
    fun release(instance: PreloadedInstance) {
        // CRITICAL FIX: Quit the old HandlerThread so repeated lock/unlock cycles NEVER leak threads!
        instance.quit()
        if (queuedInstance == null && shouldPreload()) {
            queuedInstance = preloadNextInstance(context)
        }
    }

    private fun shouldPreload(): Boolean {
        return FaceApplication.getApp().prefs.preloadFace.get()
                && LibManager.libsLoaded.get()
                && Util.isFaceUnlockEnrolled(context)
    }

    private fun preloadNextInstance(context: Context): PreloadedInstance {
        val handlerThread = HandlerThread(TAG, -2)
        handlerThread.start()
        val mFaceAuth = FacePPImpl(context)
        val instance = PreloadedInstance(mFaceAuth, handlerThread)
        if (!Util.isFaceUnlockDisabledByDPM(context) && Util.isFaceUnlockEnrolled(context)) {
            instance.handler.post(mFaceAuth::init)
        }
        return instance
    }

    companion object {
        const val TAG = "FacePPPreloader"
    }
}

class PreloadedInstance(val impl: FacePPImpl, private val thread: HandlerThread) {
    val handler: Handler = FaceHandler(this, thread.looper)
    @JvmField
    var mChallenge: Long = 0
    @JvmField
    var mChallengeCount = 0
    var stopCallback: (() -> Unit)? = null

    fun reset() {
        handler.removeMessages(MSG_CHALLENGE_TIMEOUT)
    }

    fun quit() {
        handler.removeCallbacksAndMessages(null)
        stopCallback = null
        try {
            thread.quitSafely()
        } catch (_: Throwable) {
        }
    }

    private class FaceHandler(private val instance: PreloadedInstance, looper: Looper) : Handler(looper) {
        override fun handleMessage(message: Message) {
            if (message.what == MSG_CHALLENGE_TIMEOUT) {
                instance.mChallenge = 0
                instance.mChallengeCount = 0
                instance.stopCallback?.invoke()
            }
        }
    }

    companion object {
        const val MSG_CHALLENGE_TIMEOUT = 100
    }
}