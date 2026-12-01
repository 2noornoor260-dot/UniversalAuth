package ax.nd.faceunlock.camera;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.Process;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import ax.nd.faceunlock.R;
import ax.nd.faceunlock.camera.listeners.ByteBufferCallbackListener;
import ax.nd.faceunlock.camera.listeners.CameraListener;
import ax.nd.faceunlock.camera.listeners.ErrorCallbackListener;
import ax.nd.faceunlock.camera.listeners.ReadParametersListener;
import ax.nd.faceunlock.util.Util;

import java.nio.ByteBuffer;

import static ax.nd.faceunlock.FaceConstants.MG_UNLOCK_FACE_NOT_FOUND;

public class CameraFaceAuthController {
    private static final int CAM_MSG_ERROR = 101;
    private static final int CAM_MSG_STATE_UPDATE = 102;
    private static final int CAM_MSG_OPEN = 103;
    private static final int MATCH_TIME_OUT_NO_FACE_MS = 3400;
    private static final int MATCH_TIME_OUT_WITH_FACE_MS = 5200;
    private static final int MSG_FACE_UNLOCK_COMPARE = 1003;
    private static final int MSG_FACE_UNLOCK_DETECT_AREA = 1004;
    private static final int MSG_TIME_OUT_NO_FACE = 1;
    private static final int MSG_TIME_OUT_WITH_FACE = 2;
    private static final int MAX_OPEN_RETRIES = 2;
    private static final String TAG = CameraFaceAuthController.class.getSimpleName();
    private static HandlerThread mFaceUnlockThread;
    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper(), new HandlerCallback());
    private int mOpenRetryCount = 0;

    private final CameraListener mCameraListener = new CameraListener() {
        @Override
        public void onComplete(Object unused) {
            if (!mStop) {
                mHandler.sendEmptyMessage(CAM_MSG_STATE_UPDATE);
            }
        }

        @Override
        public void onError(Exception exc) {
            if (mStop) return;
            // On rapid lock/unlock cycles, camera hardware may still be releasing for ~100ms;
            // retry cleanly before giving up!
            if (mCameraState == CameraState.CAMERA_OPENED && mOpenRetryCount < MAX_OPEN_RETRIES) {
                mOpenRetryCount++;
                Log.w(TAG, "Camera busy during open, retrying (" + mOpenRetryCount + "/" + MAX_OPEN_RETRIES + ")");
                mCameraState = CameraState.CAMERA_IDLE;
                mHandler.removeMessages(CAM_MSG_OPEN);
                mHandler.sendEmptyMessageDelayed(CAM_MSG_OPEN, 140L);
                return;
            }
            mHandler.sendEmptyMessage(CAM_MSG_ERROR);
        }
    };
    private final int mCamID;
    protected ErrorCallbackListener mErrorCallbackListener = (i, unused) -> {
        if (!this.mStop) {
            mHandler.sendEmptyMessage(CAM_MSG_ERROR);
        }
    };
    private volatile ServiceCallback mCallback;
    @SuppressWarnings("deprecation")
    private Camera.Parameters mCameraParam;
    private final ReadParametersListener mReadParamListener = new ReadParametersListener() {
        @SuppressWarnings("deprecation")
        @Override
        public void onEventCallback(int i, Object parameters) {
            mCameraParam = (Camera.Parameters) parameters;
        }
    };
    private CameraState mCameraState = CameraState.CAMERA_IDLE;
    private volatile boolean mCompareSuccess = false;
    private volatile boolean mComparing = false;
    private Handler mFaceUnlockHandler;
    private final ByteBufferCallbackListener mByteBufferListener = (i, byteBuffer) -> {
        if (!this.mComparing && !this.mStop) {
            mComparing = true;
            Handler h = this.mFaceUnlockHandler;
            if (h != null) {
                Message obtain = Message.obtain(h, MSG_FACE_UNLOCK_COMPARE);
                obtain.obj = byteBuffer;
                h.sendMessage(obtain);
            } else {
                mComparing = false;
            }
        }
    };
    private volatile ByteBuffer mFrame;
    @SuppressWarnings("deprecation")
    private Camera.Size mPreviewSize;
    private volatile boolean mStop = false;
    private SurfaceTexture mTexture = null;
    private final int mCamOpenDelay;

    public CameraFaceAuthController(Context context, ServiceCallback serviceCallback) {
        mContext = context;
        mCallback = serviceCallback;
        mCamID = CameraUtil.getFrontFacingCameraId(context);
        mCamOpenDelay = context.getResources().getInteger(R.integer.cam_open_delay_ms);
    }

    public void start() {
        Log.i(TAG, "start enter");
        mStop = false;
        mCompareSuccess = false;
        mComparing = false;
        mOpenRetryCount = 0;
        if (mCamOpenDelay > 0) {
            mHandler.sendEmptyMessageDelayed(CAM_MSG_OPEN, mCamOpenDelay);
        } else {
            mHandler.sendEmptyMessage(CAM_MSG_OPEN);
        }
    }

    private void handleCameraOpen() {
        if (mStop) return;
        if (mCamID == -1) {
            Log.d(TAG, "No front camera, stop face unlock");
            mHandler.sendEmptyMessage(CAM_MSG_ERROR);
            return;
        }
        initWorkHandler();
        mCameraState = CameraState.CAMERA_OPENED;
        CameraService.openCamera(mCamID, mErrorCallbackListener, mCameraListener);
        resetTimeout(0);
    }

    private void stopSelf() {
        mHandler.post(CameraFaceAuthController.this::stop);
    }

    public void stop() {
        if (mStop && mCameraState == CameraState.CAMERA_IDLE) return;
        Log.i(TAG, "stop enter");
        mStop = true;
        if (mFaceUnlockHandler != null) {
            mFaceUnlockHandler.removeMessages(MSG_FACE_UNLOCK_COMPARE);
            mFaceUnlockHandler.removeMessages(MSG_FACE_UNLOCK_DETECT_AREA);
        }
        mHandler.removeMessages(CAM_MSG_OPEN);
        mHandler.removeMessages(CAM_MSG_STATE_UPDATE);
        mHandler.removeMessages(CAM_MSG_ERROR);
        mHandler.removeMessages(MSG_TIME_OUT_NO_FACE);
        mHandler.removeMessages(MSG_TIME_OUT_WITH_FACE);

        if (mCameraState == CameraState.CAMERA_PREVIEW_STARTED) {
            CameraService.setPreviewCallback(null, false, null);
            CameraService.addCallbackBuffer(null, null);
            mFrame = null;
            mCameraState = CameraState.CAMERA_PREVIEW_STOPPING;
            CameraService.stopPreview(null);
            CameraService.closeCamera(null);
        } else if (mCameraState != CameraState.CAMERA_IDLE) {
            CameraService.closeCamera(null);
        }
        if (mTexture != null) {
            try {
                mTexture.release();
            } catch (Throwable ignored) {
            }
            mTexture = null;
        }
        mCameraState = CameraState.CAMERA_IDLE;
        mCallback = null;
        mComparing = false;
        Log.i(TAG, "stop exit");
    }

    public void resetTimeout(int i) {
        mHandler.removeMessages(MSG_TIME_OUT_NO_FACE);
        mHandler.removeMessages(MSG_TIME_OUT_WITH_FACE);
        mHandler.sendEmptyMessageDelayed(MSG_TIME_OUT_NO_FACE, i > 0 ? (long) i : MATCH_TIME_OUT_NO_FACE_MS);
        mHandler.sendEmptyMessageDelayed(MSG_TIME_OUT_WITH_FACE, i > 0 ? (long) i : MATCH_TIME_OUT_WITH_FACE_MS);
    }

    private void initWorkHandler() {
        if (mFaceUnlockThread == null || !mFaceUnlockThread.isAlive()) {
            mFaceUnlockThread = new HandlerThread("Camera Face unlock", Process.THREAD_PRIORITY_DISPLAY);
            mFaceUnlockThread.start();
        }
        mFaceUnlockHandler = new FaceHandler(mFaceUnlockThread.getLooper());
    }

    @SuppressWarnings("deprecation")
    public int getCurrentSensorRotationDegrees() {
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(mCamID, info);
            WindowManager wm = (WindowManager) mContext.getSystemService(Context.WINDOW_SERVICE);
            int displayRot = wm != null && wm.getDefaultDisplay() != null
                    ? wm.getDefaultDisplay().getRotation()
                    : Surface.ROTATION_0;
            int degrees = 0;
            switch (displayRot) {
                case Surface.ROTATION_90: degrees = 90; break;
                case Surface.ROTATION_180: degrees = 180; break;
                case Surface.ROTATION_270: degrees = 270; break;
                default: degrees = 0; break;
            }
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                return (info.orientation + degrees) % 360;
            }
            return (info.orientation - degrees + 360) % 360;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    @SuppressWarnings("deprecation")
    private void handleCameraStateUpdate() {
        if (!mStop) {
            int i = CameraStateOrdinal.STATE[mCameraState.ordinal()];
            if (i == 1) {
                mCameraState = CameraState.CAMERA_PARAM_READ;
                CameraService.readParameters(mReadParamListener, mCameraListener);
            } else if (i == 2) {
                if (mCameraParam == null) {
                    mHandler.sendEmptyMessage(CAM_MSG_ERROR);
                    return;
                }
                mCameraState = CameraState.CAMERA_PARAM_SET;
                mPreviewSize = CameraUtil.calBestPreviewSize(mCameraParam, 480, 640);
                int width = mPreviewSize.width;
                int height = mPreviewSize.height;
                mCameraParam.setPreviewSize(width, height);
                mCameraParam.setPreviewFormat(ImageFormat.NV21);
                mFrame = ByteBuffer.allocateDirect(getPreviewBufferSize(width, height));
                CameraService.writeParameters(mCameraListener);
                if (mFaceUnlockHandler != null) {
                    mFaceUnlockHandler.sendEmptyMessage(MSG_FACE_UNLOCK_DETECT_AREA);
                }
            } else if (i == 3) {
                mCameraState = CameraState.CAMERA_PREVIEW_STARTED;
                if (mTexture == null) {
                    mTexture = new SurfaceTexture(10);
                }
                ByteBuffer frameBuf = mFrame;
                if (frameBuf != null) {
                    CameraService.addCallbackBuffer(frameBuf.array(), null);
                }
                CameraService.setPreviewCallback(mByteBufferListener, true, null);
                CameraService.startPreview(mTexture, mCameraListener);
            } else if (i == 4) {
                CameraService.closeCamera(null);
            }
        }
    }

    private int getPreviewBufferSize(int i, int i2) {
        return (((i2 * i) * ImageFormat.getBitsPerPixel(ImageFormat.NV21)) / 8) + 32;
    }

    private enum CameraState {
        CAMERA_IDLE,
        CAMERA_OPENED,
        CAMERA_PARAM_READ,
        CAMERA_PARAM_SET,
        CAMERA_PREVIEW_STARTED,
        CAMERA_PREVIEW_STOPPING
    }

    public interface ServiceCallback {
        int handlePreviewData(byte[] bArr, int i, int i2, int rotation);

        void onCameraError();

        void onTimeout(boolean z);

        @SuppressWarnings("deprecation")
        void setDetectArea(Camera.Size size);
    }

    static class CameraStateOrdinal {
        static final int[] STATE = new int[CameraState.values().length];

        static {
            STATE[CameraState.CAMERA_OPENED.ordinal()] = 1;
            STATE[CameraState.CAMERA_PARAM_READ.ordinal()] = 2;
            STATE[CameraState.CAMERA_PARAM_SET.ordinal()] = 3;
            try {
                STATE[CameraState.CAMERA_PREVIEW_STOPPING.ordinal()] = 4;
            } catch (NoSuchFieldError ignored) {
            }
        }
    }

    class HandlerCallback implements Handler.Callback {
        @Override
        public boolean handleMessage(Message message) {
            if (mStop && message.what != CAM_MSG_OPEN) return true;
            if (message.what == MSG_TIME_OUT_NO_FACE || message.what == MSG_TIME_OUT_WITH_FACE) {
                boolean z = message.what == MSG_TIME_OUT_WITH_FACE;
                ServiceCallback cb = mCallback;
                stopSelf();
                if (cb != null) {
                    cb.onTimeout(z);
                }
            } else if (message.what == CAM_MSG_ERROR) {
                ServiceCallback cb = mCallback;
                stopSelf();
                if (cb != null) {
                    cb.onCameraError();
                }
            } else if (message.what == CAM_MSG_STATE_UPDATE) {
                handleCameraStateUpdate();
            } else if (message.what == CAM_MSG_OPEN) {
                handleCameraOpen();
            }
            return true;
        }
    }

    private class FaceHandler extends Handler {
        public FaceHandler(Looper looper) {
            super(looper);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void handleMessage(Message message) {
            if (mStop) {
                mComparing = false;
                return;
            }
            if (message.what == MSG_FACE_UNLOCK_COMPARE) {
                ByteBuffer byteBuffer = (ByteBuffer) message.obj;
                int result = -1;
                ServiceCallback cb = mCallback;
                Camera.Size size = mPreviewSize;
                if (cb != null && size != null && byteBuffer != null) {
                    int rotation = getCurrentSensorRotationDegrees();
                    result = cb.handlePreviewData(byteBuffer.array(), size.width, size.height, rotation);
                }
                if (result == 0) {
                    mCompareSuccess = true;
                    return;
                }
                if (result != MG_UNLOCK_FACE_NOT_FOUND) {
                    mHandler.removeMessages(MSG_TIME_OUT_NO_FACE);
                }
                ByteBuffer frameBuf = mFrame;
                if (!mStop && frameBuf != null) {
                    CameraService.addCallbackBuffer(frameBuf.array(), null);
                    mComparing = false;
                }
            } else if (message.what == MSG_FACE_UNLOCK_DETECT_AREA) {
                ServiceCallback cb = mCallback;
                if (cb != null && mPreviewSize != null) {
                    cb.setDetectArea(mPreviewSize);
                }
            }
        }
    }
}
