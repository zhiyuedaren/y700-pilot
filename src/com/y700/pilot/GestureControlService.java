package com.y700.pilot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.Size;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.Landmark;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 正式「隔空手势」前台服务（camera FGS，由 App 隔空手势总开关启停）：
 * - 张开五指手掌正对前摄保持约 0.6 秒 → 发送系统媒体播放/暂停键；
 * - 只伸食指绕指根顺时针/逆时针转约一圈 → 媒体音量 +1 / −1 档（AudioManager flags=0，不弹系统音量条）；
 * - 右上角悬浮状态胶囊 + 数字音量卡片，画面仅本机实时识别不保存不上传。
 */
public class GestureControlService extends Service {
    private static final String TAG = "PilotGesture";
    private static final String CHANNEL_ID = "pilot_gesture_ctrl";
    private static final int NOTIF_ID = 7304;
    private static final String MODEL_ASSET = "hand_landmarker.task";
    private static final int PREFERRED_W = 1280;
    private static final int PREFERRED_H = 720;
    private static final long INFER_MIN_INTERVAL_MS = 45L;
    private static final long POINT_RELEASE_GRACE_MS = 900L;
    private static final long STEP_COOLDOWN_MS = 140L;
    private static final float STEP_RAD = (float) Math.toRadians(330.0); // 约转一圈调一档
    private static final float NOISE_EPS_RAD = 0.018f;
    private static final float ROTATE_DELTA_MIN_RAD = 0.018f;
    private static final long PALM_ROTATE_RESET_MS = 120L;
    private static final float MAX_FRAME_DELTA_RAD = 1.0f;
    private static final float VECTOR_SMOOTH_ALPHA = 0.38f;
    private static final int MAX_TRACK_MISSES = 8;
    private static final long PALM_HOLD_MS = 600L;
    private static final long PALM_SHOW_DELAY_MS = 160L;
    private static final long PALM_RELEASE_GRACE_MS = 140L;
    private static final long PALM_COOLDOWN_MS = 1500L;
    private static final long PAUSE_COOLDOWN_MS = PALM_COOLDOWN_MS;
    private static final long ROTATE_HUD_IDLE_MS = 450L;
    private static final long PAUSE_FLASH_MS = 1200L;
    private static final long VOLUME_CARD_MS = 1600L;

    private static volatile boolean sRunning = false;
    private static volatile String sLastError = "";
    public static boolean isRunning() { return sRunning; }
    public static String lastError() { return sLastError == null ? "" : sLastError; }

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private Handler uiHandler;
    private volatile boolean running;
    private volatile boolean initialized;

    private String cameraId;
    private int previewW = PREFERRED_W;
    private int previewH = PREFERRED_H;
    private ImageReader imageReader;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private AudioManager audioManager;

    private HandLandmarker handLandmarker;
    private Bitmap frameBitmap;
    private Bitmap cropBitmap;
    private Canvas cropCanvas;
    private int[] pixelBuffer;
    private volatile boolean modelReady;
    private String modelError;

    private RectF trackBox;
    private long lastTrackSeenMs;
    private int trackMisses;
    private long frameSeq;

    private long lastInferMs;
    private long fpsWindowStart;
    private int fpsFrameCount;
    private float fps;
    private long lastInferCostMs;

    // 旋转手势状态（相机线程访问）
    private boolean gestureActive = false;
    private long lastPointingSeenMs = 0L;
    private float smoothVx = 1f, smoothVy = 0f;
    private float lastAngleRad = 0f;
    private float accumRad = 0f;
    private long lastStepMs = 0L;
    private int triggerCount = 0;
    private int lastDirection = 0;
    private int volumeDir = 0;

    // 张掌暂停手势状态（相机线程访问）
    private long palmSinceMs = -1L;
    private long palmLastSeenMs = 0L;
    private long lastPauseTriggerMs = 0L;
    private boolean pauseArmed = true;
    private int pauseTriggerCount = 0;

    // UI 共享状态
    private volatile boolean handPresent = false;
    private volatile boolean pointing = false;
    private volatile boolean palmHolding = false;
    private volatile boolean uiRotating = false;
    private volatile long lastRotationUiMs = 0L;
    private volatile float palmProgress = 0f;
    private volatile float uiAngleRad = 0f;
    private volatile float uiAccumRad = 0f;
    private volatile int volumeIndex = 0;
    private volatile int volumeMax = 15;
    private volatile String lastStepText = "等待手势";
    private volatile String toastText = "";
    private volatile long lastTriggerAtMs = 0L;
    private volatile long lastPauseTriggerAtMs = 0L;
    private volatile int uiVolumeDir = 0;
    private volatile String errorText = "";

    private GestureOverlayView overlayView;
    private WindowManager windowManager;
    private int overlayDisplayId = -1;
    private long lastUiPostMs;
    private long lastDebugLogMs;
    private static final long DEBUG_LOG_INTERVAL_MS = 100L;

    /** 跟随守护「操控权目标屏」：目标屏切到哪块屏，胶囊就渲染到哪块屏。 */
    private final Runnable overlayTargetWatch = new Runnable() {
        @Override public void run() {
            if (!running) return;
            try {
                if (Settings.canDrawOverlays(GestureControlService.this)) refreshOverlayDisplay();
            } catch (Throwable ignored) { }
            if (running && uiHandler != null) uiHandler.postDelayed(this, 500L);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "GestureControlService onCreate");
        sRunning = true;
        running = true;
        uiHandler = new Handler(getMainLooper());
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        refreshVolume();
        createChannel();
        setupOverlay();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startAsForeground();
        if (!initialized) {
            startEngine();
        }
        return START_NOT_STICKY;
    }

    private void startAsForeground() {
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_fg)
                .setContentTitle("隔空手势运行中")
                .setContentText("张掌 0.6s 暂停/播放 · 食指转圈调音量")
                .setOngoing(true);
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIF_ID, b.build());
        }
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "隔空手势", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("隔空手势前台相机服务（暂停 + 音量）");
        nm.createNotificationChannel(ch);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /** 读取守护回执的目标屏；守护未运行/心跳过期/外屏不存在时回落内置屏 0。 */
    private int resolveOverlayDisplayId() {
        try {
            DaemonStatus ds = DaemonStatus.read();
            if (ds != null && ds.isHealthy(System.currentTimeMillis(), null) && ds.targetDisplayId != 0) {
                DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                if (dm != null) {
                    Display d = dm.getDisplay(ds.targetDisplayId);
                    if (d != null && d.getDisplayId() == ds.targetDisplayId) return ds.targetDisplayId;
                }
            }
        } catch (Throwable ignored) { }
        return 0;
    }

    private void setupOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "No SYSTEM_ALERT_WINDOW permission; overlay disabled");
            return;
        }
        attachOverlayToDisplay(resolveOverlayDisplayId());
        if (uiHandler != null) {
            uiHandler.removeCallbacks(overlayTargetWatch);
            uiHandler.postDelayed(overlayTargetWatch, 500L);
        }
    }

    private void attachOverlayToDisplay(int displayId) {
        Context base = this;
        if (displayId != 0) {
            try {
                DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                Display display = dm == null ? null : dm.getDisplay(displayId);
                if (display != null && display.getDisplayId() == displayId) {
                    base = createDisplayContext(display);
                } else {
                    displayId = 0;
                }
            } catch (Throwable t) {
                Log.w(TAG, "createDisplayContext failed for display " + displayId, t);
                displayId = 0;
                base = this;
            }
        }
        WindowManager wm;
        try {
            wm = (WindowManager) base.getSystemService(Context.WINDOW_SERVICE);
        } catch (Throwable t) {
            wm = null;
        }
        if (wm == null) {
            wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            base = this;
            displayId = 0;
        }
        if (wm == null) return;
        try {
            GestureOverlayView view = new GestureOverlayView(base);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    dp(base, 300), dp(base, 212),
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.x = 0;
            lp.y = dp(base, 84);
            wm.addView(view, lp);
            overlayView = view;
            windowManager = wm;
            overlayDisplayId = displayId;
            Log.i(TAG, "Overlay added on display " + displayId
                    + " density=" + String.format(Locale.US, "%.2f", base.getResources().getDisplayMetrics().density));
        } catch (Throwable t) {
            Log.e(TAG, "setupOverlay failed on display " + displayId, t);
            overlayView = null;
            windowManager = null;
            overlayDisplayId = -1;
            if (displayId != 0) {
                // 个别 ROM 不允许普通悬浮窗落到外接屏时，回落内置屏，保证至少可见
                attachOverlayToDisplay(0);
            }
        }
    }

    private void removeOverlay() {
        if (overlayView != null && windowManager != null) {
            try { windowManager.removeView(overlayView); } catch (Throwable ignored) { }
        }
        overlayView = null;
        windowManager = null;
        overlayDisplayId = -1;
    }

    private void refreshOverlayDisplay() {
        if (!running) return;
        int want = resolveOverlayDisplayId();
        if (want == overlayDisplayId) return;
        if (overlayView == null && want == 0) return;
        Log.i(TAG, "overlay display switch " + overlayDisplayId + " -> " + want);
        removeOverlay();
        attachOverlayToDisplay(want);
    }

    private void refreshVolume() {
        try {
            volumeMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            volumeIndex = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        } catch (Throwable t) {
            Log.w(TAG, "refreshVolume failed", t);
        }
    }

    private void startEngine() {
        if (initialized) return;
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            modelError = "无相机权限";
            errorText = modelError; sLastError = errorText;
            Log.e(TAG, modelError);
            return;
        }
        initialized = true;
        running = true;
        cameraThread = new HandlerThread("pilot-gesture-ctrl");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        cameraHandler.post(new Runnable() {
            @Override public void run() {
                loadModel();
                openCamera();
            }
        });
    }

    private void loadModel() {
        long t0 = SystemClock.uptimeMillis();
        try {
            BaseOptions base = BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build();
            HandLandmarker.HandLandmarkerOptions opts =
                    HandLandmarker.HandLandmarkerOptions.builder()
                            .setBaseOptions(base)
                            .setRunningMode(RunningMode.IMAGE)
                            .setNumHands(1)
                            .setMinHandDetectionConfidence(0.5f)
                            .setMinHandPresenceConfidence(0.55f)
                            .setMinTrackingConfidence(0.55f)
                            .build();
            handLandmarker = HandLandmarker.createFromOptions(getApplicationContext(), opts);
            modelReady = true;
            Log.i(TAG, "Model loaded in " + (SystemClock.uptimeMillis() - t0) + "ms");
        } catch (Throwable t) {
            modelError = t.getClass().getSimpleName() + ": " + t.getMessage();
            errorText = modelError; sLastError = errorText;
            Log.e(TAG, "Model load failed", t);
        }
    }

    private void openCamera() {
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            cameraId = findFrontCameraId(cm);
            if (cameraId == null) {
                modelError = "未找到前置摄像头";
                errorText = modelError; sLastError = errorText;
                return;
            }
            CameraCharacteristics ch = cm.getCameraCharacteristics(cameraId);
            Size size = chooseYuvSize(ch);
            previewW = size.getWidth();
            previewH = size.getHeight();
            Log.i(TAG, "Camera " + cameraId + " yuv=" + previewW + "x" + previewH);
            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    if (!running) {
                        camera.close();
                        return;
                    }
                    cameraDevice = camera;
                    createSession(camera);
                }
                @Override public void onDisconnected(CameraDevice camera) {
                    Log.w(TAG, "Camera disconnected");
                    camera.close();
                    if (cameraDevice == camera) cameraDevice = null;
                }
                @Override public void onError(CameraDevice camera, int error) {
                    Log.e(TAG, "Camera error " + error);
                    errorText = "相机错误 " + error; sLastError = errorText;
                    camera.close();
                    if (cameraDevice == camera) cameraDevice = null;
                }
            }, cameraHandler);
        } catch (Throwable t) {
            modelError = "相机打开失败: " + t.getMessage();
            errorText = modelError; sLastError = errorText;
            Log.e(TAG, "openCamera failed", t);
        }
    }

    private String findFrontCameraId(CameraManager cm) throws CameraAccessException {
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) return id;
        }
        return null;
    }

    private Size chooseYuvSize(CameraCharacteristics ch) {
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        List<Size> yuvSizes = new ArrayList<>();
        if (map != null) {
            Size[] ys = map.getOutputSizes(ImageFormat.YUV_420_888);
            if (ys != null) yuvSizes.addAll(Arrays.asList(ys));
        }
        Size[] prefs = new Size[]{
                new Size(1920, 1080), new Size(1280, 720),
                new Size(960, 720), new Size(640, 480)
        };
        for (Size p : prefs) {
            for (Size s : yuvSizes) {
                if (s.getWidth() == p.getWidth() && s.getHeight() == p.getHeight()) return p;
            }
        }
        if (!yuvSizes.isEmpty()) return yuvSizes.get(yuvSizes.size() - 1);
        return new Size(PREFERRED_W, PREFERRED_H);
    }

    private void createSession(final CameraDevice camera) {
        try {
            if (imageReader != null) imageReader.close();
            imageReader = ImageReader.newInstance(previewW, previewH, ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader reader) {
                    onFrameAvailable(reader);
                }
            }, cameraHandler);
            List<Surface> outputs = Arrays.asList(imageReader.getSurface());
            camera.createCaptureSession(outputs, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    if (!running || cameraDevice == null) {
                        session.close();
                        return;
                    }
                    captureSession = session;
                    try {
                        CaptureRequest.Builder b =
                                camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        b.addTarget(imageReader.getSurface());
                        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        session.setRepeatingRequest(b.build(), null, cameraHandler);
                        Log.i(TAG, "Repeating request started " + previewW + "x" + previewH);
                    } catch (Throwable t) {
                        errorText = "启动采集失败: " + t.getMessage(); sLastError = errorText;
                        Log.e(TAG, "startRepeating failed", t);
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    errorText = "相机会话配置失败"; sLastError = errorText;
                    Log.e(TAG, "capture session configure failed");
                }
            }, cameraHandler);
        } catch (Throwable t) {
            errorText = "创建采集会话失败: " + t.getMessage(); sLastError = errorText;
            Log.e(TAG, "createSession failed", t);
        }
    }

    private static class Detection {
        List<NormalizedLandmark> lm;
        List<Landmark> world;
        String label = "";
        float score = 1f;
        int rx, ry, rw, rh;
        String source = "";
    }

    private void onFrameAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || !running || !modelReady || handLandmarker == null) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastInferMs < INFER_MIN_INTERVAL_MS) return;
            lastInferMs = now;

            long t0 = SystemClock.uptimeMillis();
            Bitmap bmp = yuvToBitmap(image, previewW, previewH);
            if (bmp == null) return;
            int imgW = bmp.getWidth();
            int imgH = bmp.getHeight();
            Detection det = detectForFrame(now, imgW, imgH);
            lastInferCostMs = SystemClock.uptimeMillis() - t0;

            handPresent = det != null;
            boolean isPointing = false;
            boolean openPalm = false;
            boolean indexExtended = false;
            float vxUser = 0f, vyUser = 0f;
            float vecPalm = 0f;
            if (det != null && det.lm != null && det.lm.size() >= 21) {
                List<NormalizedLandmark> lm = det.lm;
                boolean p2d = evaluatePointing2d(lm, det.rw, det.rh);
                boolean p3d = det.world != null && det.world.size() >= 21
                        && evaluatePointingWorld(det.world);
                isPointing = p2d || p3d;
                boolean o2d = evaluateOpenPalm2d(lm, det.rw, det.rh);
                boolean o3d = det.world != null && det.world.size() >= 21
                        && evaluateOpenPalmWorld(det.world);
                openPalm = o2d || o3d;
                NormalizedLandmark mcp = lm.get(5);
                NormalizedLandmark tip = lm.get(8);
                float mcpX = det.rx + mcp.x() * det.rw;
                float mcpY = det.ry + mcp.y() * det.rh;
                float tipX = det.rx + tip.x() * det.rw;
                float tipY = det.ry + tip.y() * det.rh;
                float dxFrame = tipX - mcpX;
                float dyFrame = tipY - mcpY;
                vxUser = dyFrame;
                vyUser = dxFrame;
                float len = (float) Math.hypot(vxUser, vyUser);
                float palm = Math.max(1f, Math.max(dist(lm, 0, 9, det.rw, det.rh),
                        dist(lm, 0, 5, det.rw, det.rh)));
                vecPalm = len / palm;
                indexExtended = fingerExtended(lm, 8, 6, 5, det.rw, det.rh, palm);
                if (!indexExtended && det.world != null && det.world.size() >= 21) {
                    float wpalm = Math.max(1e-4f, Math.max(dist3(det.world, 0, 9),
                            dist3(det.world, 0, 5)));
                    indexExtended = fingerExtendedWorld(det.world, 8, 6, 5, wpalm);
                }
                if (isPointing && len < palm * 0.35f) isPointing = false;
            }
            updatePalmState(openPalm, now);
            boolean palmStable = openPalm && palmSinceMs >= 0
                    && now - palmSinceMs >= PALM_ROTATE_RESET_MS;
            if (palmStable) {
                // 张掌暂停与食指旋转互斥；只有张掌姿态稳定持续时才清空旋转进度，
                // 避免旋转时单帧误判成张掌就把已经累计的圈数清零
                if (gestureActive) resetRotationState("palm");
                pointing = false;
            } else {
                pointing = isPointing;
                updateVolumeRotation(isPointing, indexExtended, vecPalm, vxUser, vyUser, now);
            }
            uiAngleRad = (float) Math.atan2(vyUser, vxUser);
            uiAccumRad = accumRad;
            updateFps(now);
            debugLog(now, det, isPointing, openPalm, indexExtended, vecPalm, palmStable);
            maybePostOverlay();
        } catch (Throwable t) {
            Log.e(TAG, "frame processing failed", t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private void resetRotationState(String reason) {
        if (gestureActive || Math.abs(accumRad) > 0.02f) {
            Log.i(TAG, "VOL GESTURE RESET reason=" + reason
                    + " accum=" + String.format(Locale.US, "%.1f°", Math.toDegrees(accumRad))
                    + " active=" + gestureActive);
        }
        gestureActive = false;
        uiRotating = false;
        lastRotationUiMs = 0L;
        accumRad = 0f;
        uiAccumRad = 0f;
        lastDirection = 0;
    }

    private void updateVolumeRotation(boolean isPointing, boolean indexExtended,
                                      float vecPalm, float vx, float vy, long now) {
        float len0 = (float) Math.hypot(vx, vy);
        if (len0 < 1e-3f) {
            if (gestureActive && now - lastPointingSeenMs > POINT_RELEASE_GRACE_MS) {
                resetRotationState("zero_vec");
            }
            return;
        }
        float nx = vx / len0, ny = vy / len0;
        // 连续旋转时手指方向一变，严格「只伸食指」姿态会被透视缩短误判；
        // 手势已开始后只检查手是否在画面内、食指「指根→指尖」向量是否仍明显伸出（>=0.5 掌长），
        // 用相对长度判据代替姿态关键点判据，避免转到某些角度就清零进度。
        boolean usable = isPointing
                || (gestureActive && handPresent && (indexExtended || vecPalm >= 0.40f));
        if (!usable) {
            if (gestureActive && now - lastPointingSeenMs > POINT_RELEASE_GRACE_MS) {
                resetRotationState(handPresent ? "not_pointing" : "hand_lost");
            }
            return;
        }
        if (!gestureActive) {
            gestureActive = true;
            uiRotating = false;
            lastRotationUiMs = 0L;
            smoothVx = nx;
            smoothVy = ny;
            lastAngleRad = (float) Math.atan2(ny, nx);
            accumRad = 0f;
            lastPointingSeenMs = now;
            lastDirection = 0;
            Log.i(TAG, "VOL GESTURE START angle="
                    + String.format(Locale.US, "%.1f°", Math.toDegrees(lastAngleRad)));
            return;
        }
        lastPointingSeenMs = now;
        smoothVx = smoothVx * (1f - VECTOR_SMOOTH_ALPHA) + nx * VECTOR_SMOOTH_ALPHA;
        smoothVy = smoothVy * (1f - VECTOR_SMOOTH_ALPHA) + ny * VECTOR_SMOOTH_ALPHA;
        float smLen = (float) Math.hypot(smoothVx, smoothVy);
        if (smLen < 1e-4f) return;
        smoothVx /= smLen;
        smoothVy /= smLen;
        float angle = (float) Math.atan2(smoothVy, smoothVx);
        float delta = wrapAngle(angle - lastAngleRad);
        lastAngleRad = angle;
        if (Math.abs(delta) > MAX_FRAME_DELTA_RAD) {
            Log.w(TAG, "angle jump ignored delta="
                    + String.format(Locale.US, "%.1f°", Math.toDegrees(delta)));
            return;
        }
        if (Math.abs(delta) < ROTATE_DELTA_MIN_RAD) {
            accumRad *= 0.93f;
        } else {
            float eff = Math.copySign(
                    Math.max(0f, Math.abs(delta) - NOISE_EPS_RAD), delta);
            accumRad += eff;
            float cap = STEP_RAD * 3f;
            if (accumRad > cap) accumRad = cap;
            if (accumRad < -cap) accumRad = -cap;
            if (Math.abs(delta) > 0.025f) lastDirection = delta > 0 ? 1 : -1;
        }
        // 悬浮提示只在真正产生旋转位移后出现，避免手刚摆出/身体晃动被误判成指向时闪一下
        if (Math.abs(delta) >= ROTATE_DELTA_MIN_RAD) {
            lastRotationUiMs = now;
            if (Math.abs(accumRad) >= 0.10f) uiRotating = true;
        } else if (uiRotating && now - lastRotationUiMs > ROTATE_HUD_IDLE_MS) {
            uiRotating = false;
        }
        if (accumRad >= STEP_RAD) {
            if (now - lastStepMs >= STEP_COOLDOWN_MS) {
                accumRad -= STEP_RAD;
                stepVolume(+1, now);
            }
        } else if (accumRad <= -STEP_RAD) {
            if (now - lastStepMs >= STEP_COOLDOWN_MS) {
                accumRad += STEP_RAD;
                stepVolume(-1, now);
            }
        }
    }

    private static float wrapAngle(float a) {
        while (a > Math.PI) a -= (float) (Math.PI * 2);
        while (a < -Math.PI) a += (float) (Math.PI * 2);
        return a;
    }

    private void stepVolume(int dir, long now) {
        lastStepMs = now;
        triggerCount++;
        lastDirection = dir;
        uiVolumeDir = dir;
        lastTriggerAtMs = SystemClock.uptimeMillis();
        try {
            int before = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            // flags=0：不弹系统音量条，避免投屏/外接屏画面变暗；音量数值由右上角悬浮卡片显示
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    dir > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    0);
            int after = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            volumeMax = max;
            volumeIndex = after;
            String sign = dir > 0 ? "+" : "−";
            if (after == before) {
                String edge = (dir > 0 && after >= max) ? "已最大" : "已最小";
                lastStepText = "音量" + edge;
                toastText = "音量已" + (dir > 0 && after >= max ? "最大" : "最小");
            } else {
                lastStepText = "音量 " + sign + "1";
                toastText = "音量 " + after + " / " + max;
            }
            Log.i(TAG, "=== VOLUME STEP #" + triggerCount + " " + sign
                    + " before=" + before + " after=" + after + " max=" + max
                    + " flags=0(no system UI) ===");
            if (uiHandler != null) {
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        if (overlayView != null) overlayView.invalidate();
                    }
                });
            }
        } catch (Throwable t) {
            lastStepText = "调节失败";
            Log.e(TAG, "adjustStreamVolume failed", t);
        }
    }

    private Detection detectForFrame(long now, int imgW, int imgH) {
        Detection det = null;
        if (trackBox != null && now - lastTrackSeenMs <= 2500L && trackMisses < MAX_TRACK_MISSES) {
            int[] c = computeTrackCrop(trackBox, imgW, imgH);
            det = detectRegion(c[0], c[1], c[2], c[3]);
            if (det != null) {
                det.source = "track";
                updateTrack(det, now);
                return det;
            }
            trackMisses++;
            if (trackMisses >= MAX_TRACK_MISSES) {
                trackBox = null;
                trackMisses = 0;
            }
        }
        det = detectRegion(0, 0, imgW, imgH);
        if (det != null) {
            det.source = "full";
            updateTrack(det, now);
            return det;
        }
        frameSeq++;
        if ((frameSeq & 1L) == 0L) {
            int tileW = Math.round(imgW * 0.64f);
            int tileH = Math.round(imgH * 0.60f);
            int[] xs = new int[]{0, imgW - tileW};
            int[] ys = new int[]{0, imgH - tileH};
            for (int ty : ys) {
                for (int tx : xs) {
                    det = detectRegion(tx, ty, tileW, tileH);
                    if (det != null) {
                        det.source = "tile";
                        updateTrack(det, now);
                        return det;
                    }
                }
            }
        }
        return null;
    }

    private Detection detectRegion(int rx, int ry, int rw, int rh) {
        try {
            Bitmap region = regionBitmap(rx, ry, rw, rh);
            if (region == null) return null;
            MPImage mpImage = new BitmapImageBuilder(region).build();
            HandLandmarkerResult result = handLandmarker.detect(mpImage);
            if (result == null || result.landmarks() == null || result.landmarks().isEmpty()) {
                return null;
            }
            List<NormalizedLandmark> lm = result.landmarks().get(0);
            if (lm == null || lm.size() < 21) return null;
            Detection d = new Detection();
            d.lm = lm;
            d.rx = rx;
            d.ry = ry;
            d.rw = rw;
            d.rh = rh;
            if (result.worldLandmarks() != null && !result.worldLandmarks().isEmpty()) {
                List<Landmark> wl = result.worldLandmarks().get(0);
                if (wl != null && wl.size() >= 21) d.world = wl;
            }
            if (result.handedness() != null && !result.handedness().isEmpty()) {
                List<Category> cats = result.handedness().get(0);
                if (cats != null && !cats.isEmpty() && cats.get(0) != null) {
                    Category c = cats.get(0);
                    d.score = c.score();
                    d.label = c.categoryName() + "("
                            + String.format(Locale.US, "%.2f", c.score()) + ")";
                }
            }
            // 置信度过滤：站在镜头前的人体/杂物偶尔会被低阈值误检成手，过滤掉低分结果
            if (d.score < 0.50f) return null;
            return d;
        } catch (Throwable t) {
            Log.e(TAG, "detectRegion failed", t);
            return null;
        }
    }

    private Bitmap regionBitmap(int rx, int ry, int rw, int rh) {
        Bitmap src = frameBitmap;
        if (src == null) return null;
        int srcW = src.getWidth();
        int srcH = src.getHeight();
        if (rx < 0) { rw += rx; rx = 0; }
        if (ry < 0) { rh += ry; ry = 0; }
        if (rx + rw > srcW) rw = srcW - rx;
        if (ry + rh > srcH) rh = srcH - ry;
        if (rw <= 0 || rh <= 0) return null;
        if (rx == 0 && ry == 0 && rw == srcW && rh == srcH) return src;
        if (cropBitmap == null || cropBitmap.getWidth() != rw || cropBitmap.getHeight() != rh) {
            cropBitmap = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888);
            cropCanvas = new Canvas(cropBitmap);
        }
        cropCanvas.drawBitmap(src, new Rect(rx, ry, rx + rw, ry + rh),
                new Rect(0, 0, rw, rh), null);
        return cropBitmap;
    }

    private int[] computeTrackCrop(RectF box, int imgW, int imgH) {
        float expand = 1.0f + 0.32f * Math.min(trackMisses, 4);
        float cw = Math.max(box.width() * 2.4f * expand, 300f);
        float ch = Math.max(box.height() * 2.0f * expand, 420f);
        int rw = Math.max(1, Math.min(imgW, Math.round(cw)));
        int rh = Math.max(1, Math.min(imgH, Math.round(ch)));
        int rx = Math.round(box.centerX() - rw / 2f);
        int ry = Math.round(box.centerY() - rh / 2f);
        if (rx < 0) rx = 0;
        if (ry < 0) ry = 0;
        if (rx > imgW - rw) rx = imgW - rw;
        if (ry > imgH - rh) ry = imgH - rh;
        return new int[]{rx, ry, rw, rh};
    }

    private void updateTrack(Detection det, long now) {
        float minX = 9f, maxX = -9f, minY = 9f, maxY = -9f;
        for (NormalizedLandmark p : det.lm) {
            float fx = det.rx + p.x() * det.rw;
            float fy = det.ry + p.y() * det.rh;
            if (fx < minX) minX = fx;
            if (fx > maxX) maxX = fx;
            if (fy < minY) minY = fy;
            if (fy > maxY) maxY = fy;
        }
        if (maxX <= minX || maxY <= minY) {
            trackBox = null;
            return;
        }
        trackBox = new RectF(minX, minY, maxX, maxY);
        lastTrackSeenMs = now;
        trackMisses = 0;
    }

    private void updateFps(long now) {
        if (fpsWindowStart == 0) fpsWindowStart = now;
        fpsFrameCount++;
        long dt = now - fpsWindowStart;
        if (dt >= 1000) {
            fps = fpsFrameCount * 1000f / dt;
            fpsFrameCount = 0;
            fpsWindowStart = now;
        }
    }

    private void maybePostOverlay() {
        long now = SystemClock.uptimeMillis();
        if (now - lastUiPostMs < 80) return;
        lastUiPostMs = now;
        if (uiHandler != null) {
            uiHandler.post(new Runnable() {
                @Override public void run() {
                    if (overlayView != null) overlayView.invalidate();
                }
            });
        }
    }

    private void debugLog(long now, Detection det, boolean isPointing, boolean openPalm,
                          boolean indexExtended, float vecPalm, boolean palmStable) {
        if (now - lastDebugLogMs < DEBUG_LOG_INTERVAL_MS) return;
        lastDebugLogMs = now;
        if (det == null) {
            Log.i(TAG, "frame: no hand, fps=" + String.format(Locale.US, "%.1f", fps)
                    + ", cost=" + lastInferCostMs + "ms");
        } else {
            String box = "";
            try {
                if (det.lm != null && det.lm.size() >= 21) {
                    float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
                    float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
                    for (NormalizedLandmark p : det.lm) {
                        float fx = det.rx + p.x() * det.rw;
                        float fy = det.ry + p.y() * det.rh;
                        if (fx < minX) minX = fx;
                        if (fx > maxX) maxX = fx;
                        if (fy < minY) minY = fy;
                        if (fy > maxY) maxY = fy;
                    }
                    float palmPx = dist(det.lm, 0, 9, det.rw, det.rh);
                    box = " box=" + Math.round(maxX - minX) + "x" + Math.round(maxY - minY)
                            + " palmPx=" + Math.round(palmPx);
                }
            } catch (Throwable ignored) { }
            Log.i(TAG, "frame: hand=1 " + det.label
                    + " point=" + isPointing
                    + " idx=" + indexExtended
                    + " palm=" + openPalm
                    + " pstable=" + palmStable
                    + " vec=" + String.format(Locale.US, "%.2f", vecPalm)
                    + box
                    + " active=" + gestureActive
                    + " vol=" + volumeIndex + "/" + volumeMax
                    + " angle=" + String.format(Locale.US, "%.1f°", Math.toDegrees(uiAngleRad))
                    + " accum=" + String.format(Locale.US, "%.1f°", Math.toDegrees(uiAccumRad))
                    + " src=" + det.source
                    + " fps=" + String.format(Locale.US, "%.1f", fps)
                    + " cost=" + lastInferCostMs + "ms");
        }
    }

    // ===== 张掌暂停手势（五指张开正对前摄，保持约 0.6s） =====
    private boolean evaluateOpenPalm2d(List<NormalizedLandmark> lm, int w, int h) {
        float palm = Math.max(1f, Math.max(dist(lm, 0, 9, w, h), dist(lm, 0, 5, w, h)));
        if (!fingerExtended(lm, 8, 6, 5, w, h, palm)) return false;
        if (!fingerExtended(lm, 12, 10, 9, w, h, palm)) return false;
        if (!fingerExtended(lm, 16, 14, 13, w, h, palm)) return false;
        if (!fingerExtended(lm, 20, 18, 17, w, h, palm)) return false;
        // 拇指张开：拇指尖远离食指根 / 拇指根
        return dist(lm, 4, 5, w, h) > palm * 0.45f
                || dist(lm, 4, 2, w, h) > palm * 0.34f;
    }

    private boolean evaluateOpenPalmWorld(List<Landmark> lm) {
        float palm = Math.max(1e-4f, Math.max(dist3(lm, 0, 9), dist3(lm, 0, 5)));
        if (!fingerExtendedWorld(lm, 8, 6, 5, palm)) return false;
        if (!fingerExtendedWorld(lm, 12, 10, 9, palm)) return false;
        if (!fingerExtendedWorld(lm, 16, 14, 13, palm)) return false;
        if (!fingerExtendedWorld(lm, 20, 18, 17, palm)) return false;
        return dist3(lm, 4, 5) > palm * 0.42f || dist3(lm, 4, 2) > palm * 0.30f;
    }

    private void updatePalmState(boolean openPalm, long now) {
        if (openPalm) {
            if (palmSinceMs < 0) palmSinceMs = now;
            palmLastSeenMs = now;
            long held = now - palmSinceMs;
            if (pauseArmed && held >= PALM_HOLD_MS && now - lastPauseTriggerMs >= PAUSE_COOLDOWN_MS) {
                lastPauseTriggerMs = now;
                lastPauseTriggerAtMs = now;
                pauseArmed = false;
                pauseTriggerCount++;
                palmHolding = false;
                palmProgress = 1f;
                triggerPausePlay();
                Log.i(TAG, "=== PALM TRIGGER #" + pauseTriggerCount
                        + " media play/pause (held=" + held + "ms) ===");
                return;
            }
            palmHolding = pauseArmed && held >= PALM_SHOW_DELAY_MS;
            palmProgress = Math.min(1f, Math.max(0f, held / (float) PALM_HOLD_MS));
        } else {
            if (palmSinceMs >= 0 && now - palmLastSeenMs > PALM_RELEASE_GRACE_MS) {
                palmSinceMs = -1L;
                palmHolding = false;
                palmProgress = 0f;
            }
            if (palmSinceMs < 0 && !pauseArmed && now - lastPauseTriggerMs >= PAUSE_COOLDOWN_MS) {
                pauseArmed = true;
            }
        }
    }

    private void triggerPausePlay() {
        try {
            audioManager.dispatchMediaKeyEvent(new KeyEvent(
                    KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        } catch (Throwable t) {
            Log.e(TAG, "dispatchMediaKeyEvent failed", t);
        }
    }

    // ===== 指向手势判定（只伸食指，其余三指弯曲） =====
    private boolean evaluatePointing2d(List<NormalizedLandmark> lm, int w, int h) {
        float palm = Math.max(1f, Math.max(dist(lm, 0, 9, w, h), dist(lm, 0, 5, w, h)));
        float dIndex = dist(lm, 0, 8, w, h);
        float dMid = dist(lm, 0, 12, w, h);
        float dRing = dist(lm, 0, 16, w, h);
        float dPinky = dist(lm, 0, 20, w, h);
        if (dIndex < palm * 0.75f) return false;
        if (!fingerExtended(lm, 8, 6, 5, w, h, palm)) return false;
        if (dist(lm, 8, 6, w, h) < palm * 0.18f) return false;
        if (dIndex <= dMid * 1.10f || dIndex <= dRing * 1.10f || dIndex <= dPinky * 1.10f) {
            return false;
        }
        return fingerCurled(lm, 12, 10, 9, w, h)
                && fingerCurled(lm, 16, 14, 13, w, h)
                && fingerCurled(lm, 20, 18, 17, w, h);
    }

    private boolean evaluatePointingWorld(List<Landmark> lm) {
        float palm = Math.max(1e-4f, Math.max(dist3(lm, 0, 9), dist3(lm, 0, 5)));
        float dIndex = dist3(lm, 0, 8);
        float dMid = dist3(lm, 0, 12);
        float dRing = dist3(lm, 0, 16);
        float dPinky = dist3(lm, 0, 20);
        if (dIndex < palm * 0.75f) return false;
        if (!fingerExtendedWorld(lm, 8, 6, 5, palm)) return false;
        if (dist3(lm, 8, 6) < palm * 0.18f) return false;
        if (dIndex <= dMid * 1.10f || dIndex <= dRing * 1.10f || dIndex <= dPinky * 1.10f) {
            return false;
        }
        return fingerCurledWorld(lm, 12, 10) && fingerCurledWorld(lm, 16, 14)
                && fingerCurledWorld(lm, 20, 18);
    }

    private boolean fingerExtended(List<NormalizedLandmark> lm, int tip, int pip, int mcp,
                                   int w, int h, float palm) {
        float dTip = dist(lm, 0, tip, w, h);
        float dPip = dist(lm, 0, pip, w, h);
        float dMcp = dist(lm, 0, mcp, w, h);
        return dTip > dPip * 1.04f && dTip > dMcp * 1.12f && dTip > palm * 1.08f;
    }

    private boolean fingerCurled(List<NormalizedLandmark> lm, int tip, int pip, int mcp,
                                 int w, int h) {
        return dist(lm, 0, tip, w, h) < dist(lm, 0, pip, w, h) * 1.12f;
    }

    private boolean fingerExtendedWorld(List<Landmark> lm, int tip, int pip, int mcp, float palm) {
        float dTip = dist3(lm, 0, tip);
        float dPip = dist3(lm, 0, pip);
        float dMcp = dist3(lm, 0, mcp);
        return dTip > dPip * 1.03f && dTip > dMcp * 1.10f && dTip > palm * 1.05f;
    }

    private boolean fingerCurledWorld(List<Landmark> lm, int tip, int pip) {
        return dist3(lm, 0, tip) < dist3(lm, 0, pip) * 1.12f;
    }

    private static float dist(List<NormalizedLandmark> lm, int a, int b, int w, int h) {
        NormalizedLandmark pa = lm.get(a);
        NormalizedLandmark pb = lm.get(b);
        float dx = (pa.x() - pb.x()) * w;
        float dy = (pa.y() - pb.y()) * h;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private static float dist3(List<Landmark> lm, int a, int b) {
        Landmark pa = lm.get(a);
        Landmark pb = lm.get(b);
        float dx = pa.x() - pb.x();
        float dy = pa.y() - pb.y();
        float dz = pa.z() - pb.z();
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private Bitmap yuvToBitmap(Image image, int w, int h) {
        Image.Plane yPlane = image.getPlanes()[0];
        Image.Plane uPlane = image.getPlanes()[1];
        Image.Plane vPlane = image.getPlanes()[2];
        ByteBuffer yBuf = yPlane.getBuffer();
        ByteBuffer uBuf = uPlane.getBuffer();
        ByteBuffer vBuf = vPlane.getBuffer();
        int yRowStride = yPlane.getRowStride();
        int uRowStride = uPlane.getRowStride();
        int vRowStride = vPlane.getRowStride();
        int uPixStride = uPlane.getPixelStride();
        int vPixStride = vPlane.getPixelStride();
        int uvW = (w + 1) / 2;
        int uvH = (h + 1) / 2;
        int outW = h;
        int outH = w;
        if (frameBitmap == null || frameBitmap.getWidth() != outW || frameBitmap.getHeight() != outH) {
            frameBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            pixelBuffer = new int[w * h];
        }
        if (pixelBuffer == null) pixelBuffer = new int[w * h];
        int[] out = pixelBuffer;
        byte[] yRow0 = new byte[w];
        byte[] yRow1 = new byte[w];
        byte[] uRow = new byte[Math.max(uvW * uPixStride, uvW + 1)];
        byte[] vRow = new byte[Math.max(uvW * vPixStride, uvW + 1)];
        for (int y = 0; y < h; y += 2) {
            yBuf.position(y * yRowStride);
            yBuf.get(yRow0, 0, w);
            if (y + 1 < h) {
                yBuf.position((y + 1) * yRowStride);
                yBuf.get(yRow1, 0, w);
            }
            int uvRow = y / 2;
            if (uvRow < uvH) {
                uBuf.position(uvRow * uRowStride);
                uBuf.get(uRow, 0, Math.min(uRow.length, uBuf.remaining()));
                vBuf.position(uvRow * vRowStride);
                vBuf.get(vRow, 0, Math.min(vRow.length, vBuf.remaining()));
            }
            for (int x = 0; x < w; x += 2) {
                int destRow0 = (w - 1 - x) * outW;
                int destRow1 = (x + 1 < w) ? (w - 2 - x) * outW : 0;
                int uvX = x / 2;
                int u = (uRow[uvX * uPixStride] & 0xFF) - 128;
                int v = (vRow[uvX * vPixStride] & 0xFF) - 128;
                int rTerm = (1436 * v) >> 10;
                int gTerm = -((352 * u + 731 * v) >> 10);
                int bTerm = (1815 * u) >> 10;
                int y00 = (yRow0[x] & 0xFF);
                out[destRow0 + y] = pack(y00, rTerm, gTerm, bTerm);
                if (x + 1 < w) {
                    int y01 = (yRow0[x + 1] & 0xFF);
                    out[destRow1 + y] = pack(y01, rTerm, gTerm, bTerm);
                }
                if (y + 1 < h) {
                    int y10 = (yRow1[x] & 0xFF);
                    out[destRow0 + y + 1] = pack(y10, rTerm, gTerm, bTerm);
                    if (x + 1 < w) {
                        int y11 = (yRow1[x + 1] & 0xFF);
                        out[destRow1 + y + 1] = pack(y11, rTerm, gTerm, bTerm);
                    }
                }
            }
        }
        frameBitmap.setPixels(out, 0, outW, 0, 0, outW, outH);
        return frameBitmap;
    }

    private static int pack(int y, int rTerm, int gTerm, int bTerm) {
        int r = clamp(y + rTerm);
        int g = clamp(y + gTerm);
        int b = clamp(y + bTerm);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "GestureControlService onDestroy");
        running = false;
        sRunning = false;
        sLastError = "";
        Handler h = cameraHandler;
        cameraHandler = null;
        if (h != null) {
            h.post(new Runnable() {
                @Override public void run() {
                    closeCamera();
                    if (handLandmarker != null) {
                        try { handLandmarker.close(); } catch (Throwable ignored) { }
                        handLandmarker = null;
                    }
                }
            });
        }
        if (cameraThread != null) {
            try { cameraThread.quitSafely(); } catch (Throwable ignored) { }
            cameraThread = null;
        }
        if (uiHandler != null) uiHandler.removeCallbacks(overlayTargetWatch);
        removeOverlay();
        initialized = false;
        stopForeground(true);
        super.onDestroy();
    }

    private void closeCamera() {
        if (captureSession != null) {
            try { captureSession.close(); } catch (Throwable ignored) { }
            captureSession = null;
        }
        if (cameraDevice != null) {
            try { cameraDevice.close(); } catch (Throwable ignored) { }
            cameraDevice = null;
        }
        if (imageReader != null) {
            try { imageReader.close(); } catch (Throwable ignored) { }
            imageReader = null;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** 右上角悬浮反馈：上方状态胶囊，下方数字音量卡片（不调用系统音量条，避免投屏变暗）。 */
    private class GestureOverlayView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        GestureOverlayView(Context context) {
            super(context);
            textPaint.setColor(Color.WHITE);
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeJoin(Paint.Join.ROUND);
            iconPaint.setStyle(Paint.Style.STROKE);
        }

        private void drawHand(Canvas canvas, float cx, float cy, float size, int color, float stroke) {
            iconPaint.setColor(color);
            iconPaint.setStrokeWidth(stroke);
            float k = size / 48f;
            canvas.save();
            canvas.translate(cx - size / 2f, cy - size / 2f);
            canvas.scale(k, k);
            canvas.drawLine(18f, 22f, 18f, 12f, iconPaint);
            canvas.drawLine(23f, 20f, 23f, 9.5f, iconPaint);
            canvas.drawLine(28f, 20f, 28f, 11f, iconPaint);
            canvas.drawLine(33f, 23f, 33f, 16f, iconPaint);
            android.graphics.Path palm = new android.graphics.Path();
            palm.moveTo(18f, 23f);
            palm.lineTo(33f, 23f);
            palm.cubicTo(38f, 23f, 38.5f, 29f, 38f, 34f);
            palm.cubicTo(37.5f, 40f, 33.8f, 45f, 27.5f, 45f);
            palm.lineTo(26f, 45f);
            palm.cubicTo(22f, 45f, 19.5f, 43f, 17.5f, 40f);
            palm.lineTo(12.5f, 32f);
            palm.cubicTo(11.5f, 30f, 13.8f, 28f, 15.8f, 29.8f);
            canvas.drawPath(palm, iconPaint);
            canvas.restore();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            // 空闲时整层透明不绘制，只在真正识别到手势/触发反馈时短暂出现
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
            int w = getWidth();
            float d = getResources().getDisplayMetrics().density;
            long now = SystemClock.uptimeMillis();
            boolean err = errorText != null && !errorText.isEmpty();
            boolean flash = !err && now - lastPauseTriggerAtMs < PAUSE_FLASH_MS;
            boolean holding = !err && palmHolding && !flash;
            boolean volShow = !err && lastTriggerAtMs > 0L && now - lastTriggerAtMs < VOLUME_CARD_MS;
            boolean rotating = !err && !flash && !holding && !volShow && uiRotating
                    && lastRotationUiMs > 0L && now - lastRotationUiMs < ROTATE_HUD_IDLE_MS;
            if (!err && !flash && !holding && !volShow && !rotating) return;

            float absAcc = Math.abs(uiAccumRad);
            float rotProgress = Math.max(0f, Math.min(1f, absAcc / STEP_RAD));
            int rotPct = Math.round(rotProgress * 100f);
            boolean showRing = holding || rotating;
            boolean showCheck = flash || volShow;

            // 先确定标题与副标题，再按文字宽度收窄胶囊，居中显示在屏幕顶部
            String title, sub;
            if (err) {
                title = "隔空手势 · 异常";
                sub = errorText;
            } else if (flash) {
                title = "已触发 · 暂停 / 播放";
                sub = "1.2 秒后可再次张掌";
            } else if (holding) {
                title = "检测到手掌 · 保持中";
                sub = "继续张掌约 0.3 秒";
            } else if (volShow) {
                String stepTitle = lastStepText == null ? "" : lastStepText;
                if (stepTitle.startsWith("音量")) stepTitle = stepTitle.substring(2).trim();
                if (stepTitle.isEmpty()) stepTitle = "已调节";
                if ("+1".equals(stepTitle) || "−1".equals(stepTitle)) stepTitle = stepTitle + " 档";
                title = "隔空音量 · " + stepTitle;
                sub = "数字音量 · 不弹系统音量条";
            } else {
                title = "隔空音量 · 旋转中";
                if (rotPct < 3) {
                    sub = uiAccumRad >= 0f ? "顺时针转圈 → 音量 +1" : "逆时针转圈 → 音量 −1";
                } else {
                    sub = String.format(Locale.US, "%s转圈 %d%% → 音量 %s",
                            uiAccumRad >= 0f ? "顺时针" : "逆时针", rotPct,
                            uiAccumRad >= 0f ? "+1" : "−1");
                }
            }

            float pillH = 56f * d;
            float maxTextW = Math.max(60f * d, w - 53f * d - (showRing || showCheck ? 44f * d : 16f * d));
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setFakeBoldText(true);
            textPaint.setTextSize(13f * d);
            float titleW = textPaint.measureText(title);
            textPaint.setFakeBoldText(false);
            textPaint.setTextSize(10.5f * d);
            if (textPaint.measureText(sub) > maxTextW) {
                int n = sub.length();
                while (n > 1 && textPaint.measureText(sub.substring(0, n) + "…") > maxTextW) n--;
                sub = sub.substring(0, n) + "…";
            }
            float subW = textPaint.measureText(sub);
            float textW = Math.max(titleW, subW);
            float trailing = showRing || showCheck ? 44f * d : 16f * d;
            float pillW = Math.min(w, 53f * d + textW + trailing);
            float pillLeft = (w - pillW) / 2f;
            float pillRight = pillLeft + pillW;

            // ---- 状态胶囊（仅手势进行中 / 触发反馈时出现，屏幕顶部居中） ----
            r.set(pillLeft, 0, pillRight, pillH);
            bgPaint.setStyle(Paint.Style.FILL);
            bgPaint.setColor(Color.argb(210, 15, 23, 42));
            canvas.drawRoundRect(r, pillH / 2f, pillH / 2f, bgPaint);
            accentPaint.setStyle(Paint.Style.STROKE);
            accentPaint.setStrokeWidth((flash ? 3f : 1.2f) * d);
            accentPaint.setColor(err ? Color.argb(210, 252, 165, 165)
                    : (flash ? Color.parseColor("#60A5FA") : Color.argb(130, 147, 197, 253)));
            r.set(pillLeft + 0.6f * d, 0.6f * d, pillRight - 0.6f * d, pillH - 0.6f * d);
            canvas.drawRoundRect(r, pillH / 2f, pillH / 2f, accentPaint);
            accentPaint.setStyle(Paint.Style.FILL);

            // 左侧圆形手势图标
            float icx = pillLeft + 29f * d, icy = pillH / 2f, icr = 17f * d;
            accentPaint.setColor(Color.argb(78, 43, 107, 255));
            canvas.drawCircle(icx, icy, icr, accentPaint);
            drawHand(canvas, icx, icy, 24f * d, Color.parseColor("#93C5FD"), 2.4f * d);

            // 标题 + 副标题
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setFakeBoldText(true);
            textPaint.setTextSize(13f * d);
            textPaint.setColor(Color.WHITE);
            canvas.drawText(title, pillLeft + 53f * d, 24f * d, textPaint);
            textPaint.setFakeBoldText(false);
            textPaint.setTextSize(10.5f * d);
            textPaint.setColor(err ? Color.parseColor("#FCA5A5") : Color.parseColor("#93C5FD"));
            canvas.drawText(sub, pillLeft + 53f * d, 42f * d, textPaint);

            // 右侧：保持/旋转进度环 或 触发对勾
            if (showRing) {
                float rcx = pillRight - 25f * d, rcy = pillH / 2f, rr = 11.5f * d;
                float prog = holding ? palmProgress : rotProgress;
                accentPaint.setStyle(Paint.Style.STROKE);
                accentPaint.setStrokeWidth(3f * d);
                accentPaint.setStrokeCap(Paint.Cap.ROUND);
                accentPaint.setColor(Color.argb(90, 148, 163, 184));
                canvas.drawCircle(rcx, rcy, rr, accentPaint);
                if (holding) {
                    accentPaint.setColor(Color.parseColor("#60A5FA"));
                } else {
                    accentPaint.setColor(uiAccumRad >= 0f ? Color.parseColor("#60A5FA")
                            : Color.parseColor("#FBBF24"));
                }
                canvas.drawArc(new RectF(rcx - rr, rcy - rr, rcx + rr, rcy + rr),
                        -90f, 360f * Math.max(0f, Math.min(1f, prog)), false, accentPaint);
                accentPaint.setStyle(Paint.Style.FILL);
            } else if (showCheck) {
                float rcx = pillRight - 25f * d, rcy = pillH / 2f, rr = 12f * d;
                accentPaint.setColor(Color.parseColor("#2B6BFF"));
                canvas.drawCircle(rcx, rcy, rr, accentPaint);
                iconPaint.setColor(Color.WHITE);
                iconPaint.setStrokeWidth(2.4f * d);
                canvas.drawLine(rcx - 5f * d, rcy, rcx - 1.5f * d, rcy + 3.5f * d, iconPaint);
                canvas.drawLine(rcx - 1.5f * d, rcy + 3.5f * d, rcx + 5.5f * d, rcy - 3.5f * d, iconPaint);
            }

            // ---- 数字音量卡片（仅档位变化后短暂显示） ----
            if (volShow) {
                float cardTop = 66f * d;
                float cardW = 242f * d;
                float cardLeft = (w - cardW) / 2f;
                float cardRight = cardLeft + cardW;
                float cardBottom = cardTop + 116f * d;
                r.set(cardLeft, cardTop, cardRight, cardBottom);
                bgPaint.setStyle(Paint.Style.FILL);
                bgPaint.setColor(Color.argb(232, 15, 23, 42));
                canvas.drawRoundRect(r, 16f * d, 16f * d, bgPaint);
                accentPaint.setStyle(Paint.Style.STROKE);
                accentPaint.setStrokeWidth(1.2f * d);
                accentPaint.setColor(Color.argb(140, 96, 165, 250));
                canvas.drawRoundRect(r, 16f * d, 16f * d, accentPaint);
                accentPaint.setStyle(Paint.Style.FILL);

                float x0 = cardLeft + 14f * d;
                float x1 = cardRight - 14f * d;
                textPaint.setTextAlign(Paint.Align.LEFT);
                textPaint.setFakeBoldText(true);
                textPaint.setTextSize(10.5f * d);
                textPaint.setColor(Color.parseColor("#93C5FD"));
                canvas.drawText("隔空音量 · 媒体音量", x0, cardTop + 20f * d, textPaint);

                // 方向胶囊
                String dir = uiVolumeDir < 0 ? "逆时针 −1" : "顺时针 +1";
                if (uiVolumeDir > 0 && volumeIndex >= volumeMax) dir = "已最大";
                if (uiVolumeDir < 0 && volumeIndex <= 0) dir = "已最小";
                textPaint.setFakeBoldText(false);
                textPaint.setTextSize(9.5f * d);
                float dw = textPaint.measureText(dir);
                float chipW = dw + 14f * d;
                float chipH = 18f * d;
                float chipL = x1 - chipW, chipT = cardTop + 9f * d;
                barPaint.setColor(Color.argb(36, 147, 197, 253));
                r.set(chipL, chipT, x1, chipT + chipH);
                canvas.drawRoundRect(r, chipH / 2f, chipH / 2f, barPaint);
                textPaint.setColor(Color.parseColor("#E2E8F0"));
                canvas.drawText(dir, chipL + 7f * d, chipT + 13f * d, textPaint);

                // 大号数字 + / 15
                textPaint.setFakeBoldText(true);
                textPaint.setTextSize(34f * d);
                textPaint.setColor(Color.WHITE);
                String num = String.valueOf(volumeIndex);
                float baseY = cardTop + 64f * d;
                canvas.drawText(num, x0, baseY, textPaint);
                float numW = textPaint.measureText(num);
                textPaint.setTextSize(13f * d);
                textPaint.setColor(Color.parseColor("#94A3B8"));
                canvas.drawText("/ " + volumeMax, x0 + numW + 5f * d, baseY, textPaint);

                // 音量档位条
                float trackL = x0, trackR = x1, trackT = cardTop + 76f * d, trackB = trackT + 8f * d;
                barPaint.setColor(Color.argb(64, 148, 163, 184));
                r.set(trackL, trackT, trackR, trackB);
                canvas.drawRoundRect(r, 4f * d, 4f * d, barPaint);
                float frac = volumeMax <= 0 ? 0f : Math.max(0f, Math.min(1f, volumeIndex / (float) volumeMax));
                if (frac > 0f) {
                    barPaint.setColor(Color.parseColor("#3B82F6"));
                    r.set(trackL, trackT, trackL + (trackR - trackL) * frac, trackB);
                    canvas.drawRoundRect(r, 4f * d, 4f * d, barPaint);
                }

                // 底部方向提示
                textPaint.setFakeBoldText(false);
                textPaint.setTextSize(9.5f * d);
                textPaint.setColor(Color.parseColor("#94A3B8"));
                textPaint.setTextAlign(Paint.Align.LEFT);
                canvas.drawText("逆时针 ←", x0, cardTop + 104f * d, textPaint);
                textPaint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText("约转一圈一档", (x0 + x1) / 2f, cardTop + 104f * d, textPaint);
                textPaint.setTextAlign(Paint.Align.RIGHT);
                canvas.drawText("→ 顺时针", x1, cardTop + 104f * d, textPaint);
                textPaint.setTextAlign(Paint.Align.LEFT);
            }

            if (holding || rotating || flash || volShow) postInvalidateDelayed(60);
        }
    }
}