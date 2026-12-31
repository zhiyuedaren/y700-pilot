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
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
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
import android.view.Gravity;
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
 * 隔空音量后台实验服务（camera 前台服务）：
 * - 在 B 站等其它 App 前台播放时后台用前置摄像头识别「只伸食指绕指根顺时针/逆时针旋转」；
 * - 每约 26° 直接调整媒体音量（AudioManager flags=0，不弹系统音量条，避免投屏变暗）；
 * - 右上角悬浮一个小卡片显示当前数字音量（如「音量 8 / 15」）与下一档进度。
 */
public class GestureVolumeService extends Service {
    private static final String TAG = "PilotVolumeSvc";
    private static final String CHANNEL_ID = "pilot_volume";
    private static final int NOTIF_ID = 7302;
    private static final String MODEL_ASSET = "hand_landmarker.task";
    private static final int PREFERRED_W = 1280;
    private static final int PREFERRED_H = 720;
    private static final long INFER_MIN_INTERVAL_MS = 45L;
    private static final long POINT_RELEASE_GRACE_MS = 260L;
    private static final long STEP_COOLDOWN_MS = 140L;
    private static final float STEP_RAD = (float) Math.toRadians(330.0); // 约转一圈调一档
    private static final float NOISE_EPS_RAD = 0.006f;
    private static final float MAX_FRAME_DELTA_RAD = 1.0f;
    private static final float VECTOR_SMOOTH_ALPHA = 0.38f;
    private static final int MAX_TRACK_MISSES = 8;

    private static volatile boolean sRunning = false;
    public static boolean isRunning() { return sRunning; }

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

    // UI 共享状态
    private volatile boolean handPresent = false;
    private volatile boolean pointing = false;
    private volatile float uiAngleRad = 0f;
    private volatile float uiAccumRad = 0f;
    private volatile int volumeIndex = 0;
    private volatile int volumeMax = 15;
    private volatile String lastStepText = "等待手势";
    private volatile String toastText = "";
    private volatile long lastTriggerAtMs = 0L;
    private volatile String errorText = "";

    private VolumeOverlayView overlayView;
    private WindowManager windowManager;
    private long lastUiPostMs;
    private long lastDebugLogMs;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "GestureVolumeService onCreate");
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
                .setContentTitle("隔空音量运行中")
                .setContentText("食指绕指根顺/逆时针转一圈 = 媒体音量一档")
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
                CHANNEL_ID, "隔空音量", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("隔空音量后台相机服务");
        nm.createNotificationChannel(ch);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void setupOverlay() {
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) return;
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "No SYSTEM_ALERT_WINDOW permission; overlay disabled");
            return;
        }
        try {
            overlayView = new VolumeOverlayView(this);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    dp(252), dp(146),
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = dp(18);
            lp.y = dp(84);
            windowManager.addView(overlayView, lp);
            Log.i(TAG, "Overlay added");
        } catch (Throwable t) {
            Log.e(TAG, "setupOverlay failed", t);
            overlayView = null;
        }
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
            errorText = modelError;
            Log.e(TAG, modelError);
            return;
        }
        initialized = true;
        running = true;
        cameraThread = new HandlerThread("pilot-volume-svc");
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
                            .setMinHandDetectionConfidence(0.25f)
                            .setMinHandPresenceConfidence(0.4f)
                            .setMinTrackingConfidence(0.4f)
                            .build();
            handLandmarker = HandLandmarker.createFromOptions(getApplicationContext(), opts);
            modelReady = true;
            Log.i(TAG, "Model loaded in " + (SystemClock.uptimeMillis() - t0) + "ms");
        } catch (Throwable t) {
            modelError = t.getClass().getSimpleName() + ": " + t.getMessage();
            errorText = modelError;
            Log.e(TAG, "Model load failed", t);
        }
    }

    private void openCamera() {
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            cameraId = findFrontCameraId(cm);
            if (cameraId == null) {
                modelError = "未找到前置摄像头";
                errorText = modelError;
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
                    errorText = "相机错误 " + error;
                    camera.close();
                    if (cameraDevice == camera) cameraDevice = null;
                }
            }, cameraHandler);
        } catch (Throwable t) {
            modelError = "相机打开失败: " + t.getMessage();
            errorText = modelError;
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
                        errorText = "启动采集失败: " + t.getMessage();
                        Log.e(TAG, "startRepeating failed", t);
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    errorText = "相机会话配置失败";
                    Log.e(TAG, "capture session configure failed");
                }
            }, cameraHandler);
        } catch (Throwable t) {
            errorText = "创建采集会话失败: " + t.getMessage();
            Log.e(TAG, "createSession failed", t);
        }
    }

    private static class Detection {
        List<NormalizedLandmark> lm;
        List<Landmark> world;
        String label = "";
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
            boolean indexExtended = false;
            float vxUser = 0f, vyUser = 0f;
            float vecPalm = 0f;
            if (det != null && det.lm != null && det.lm.size() >= 21) {
                List<NormalizedLandmark> lm = det.lm;
                boolean p2d = evaluatePointing2d(lm, det.rw, det.rh);
                boolean p3d = det.world != null && det.world.size() >= 21
                        && evaluatePointingWorld(det.world);
                isPointing = p2d || p3d;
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
            pointing = isPointing;
            updateVolumeRotation(isPointing, indexExtended, vecPalm, vxUser, vyUser, now);
            uiAngleRad = (float) Math.atan2(vyUser, vxUser);
            uiAccumRad = accumRad;
            updateFps(now);
            debugLog(now, det, isPointing);
            maybePostOverlay();
        } catch (Throwable t) {
            Log.e(TAG, "frame processing failed", t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private void resetRotationState() {
        gestureActive = false;
        accumRad = 0f;
        uiAccumRad = 0f;
        lastDirection = 0;
    }

    private void updateVolumeRotation(boolean isPointing, boolean indexExtended,
                                      float vecPalm, float vx, float vy, long now) {
        float len0 = (float) Math.hypot(vx, vy);
        if (len0 < 1e-3f) {
            if (gestureActive && now - lastPointingSeenMs > POINT_RELEASE_GRACE_MS) {
                resetRotationState();
            }
            return;
        }
        float nx = vx / len0, ny = vy / len0;
        // 连续旋转时手指方向一变，严格「只伸食指」姿态会被透视缩短误判；
        // 手势已开始后只检查手是否在画面内、食指「指根→指尖」向量是否仍明显伸出（>=0.5 掌长），
        // 用相对长度判据代替姿态关键点判据，避免转到某些角度就清零进度。
        boolean usable = isPointing
                || (gestureActive && handPresent && vecPalm >= 0.50f);
        if (!usable) {
            long grace = handPresent ? POINT_RELEASE_GRACE_MS : 400L;
            if (gestureActive && now - lastPointingSeenMs > grace) {
                resetRotationState();
            }
            return;
        }
        if (!gestureActive) {
            gestureActive = true;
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
        if (Math.abs(delta) < 0.012f) {
            accumRad *= 0.93f;
        } else {
            float eff = Math.copySign(
                    Math.max(0f, Math.abs(delta) - NOISE_EPS_RAD), delta);
            accumRad += eff;
            float cap = STEP_RAD * 3f;
            if (accumRad > cap) accumRad = cap;
            if (accumRad < -cap) accumRad = -cap;
            if (Math.abs(delta) > 0.02f) lastDirection = delta > 0 ? 1 : -1;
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
                    d.label = c.categoryName() + "("
                            + String.format(Locale.US, "%.2f", c.score()) + ")";
                }
            }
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

    private void debugLog(long now, Detection det, boolean isPointing) {
        if (now - lastDebugLogMs < 400) return;
        lastDebugLogMs = now;
        if (det == null) {
            Log.i(TAG, "frame: no hand, fps=" + String.format(Locale.US, "%.1f", fps)
                    + ", cost=" + lastInferCostMs + "ms");
        } else {
            Log.i(TAG, "frame: hand=1 " + det.label + " point=" + isPointing
                    + " vol=" + volumeIndex + "/" + volumeMax
                    + " angle=" + String.format(Locale.US, "%.1f°", Math.toDegrees(uiAngleRad))
                    + " accum=" + String.format(Locale.US, "%.1f°", Math.toDegrees(uiAccumRad))
                    + " src=" + det.source
                    + " fps=" + String.format(Locale.US, "%.1f", fps)
                    + " cost=" + lastInferCostMs + "ms");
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
        Log.i(TAG, "GestureVolumeService onDestroy");
        running = false;
        sRunning = false;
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
        if (overlayView != null && windowManager != null) {
            try { windowManager.removeView(overlayView); } catch (Throwable ignored) { }
            overlayView = null;
        }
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

    /** 右上角悬浮数字音量卡片：只显示我们自己的数字反馈，不触发系统音量条。 */
    private class VolumeOverlayView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF tmpRect = new RectF();

        VolumeOverlayView(Context context) {
            super(context);
            bgPaint.setColor(Color.argb(225, 15, 23, 42));
            accentPaint.setColor(Color.parseColor("#2B6BFF"));
            textPaint.setColor(Color.WHITE);
            barPaint.setColor(Color.parseColor("#60A5FA"));
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            float d = getResources().getDisplayMetrics().density;
            tmpRect.set(0, 0, w, h);
            bgPaint.setColor(Color.argb(228, 15, 23, 42));
            canvas.drawRoundRect(tmpRect, 18f * d, 18f * d, bgPaint);

            boolean flash = SystemClock.uptimeMillis() - lastTriggerAtMs < 700;
            float stroke = flash ? 3.5f * d : 1.5f * d;
            accentPaint.setStyle(Paint.Style.STROKE);
            accentPaint.setStrokeWidth(stroke);
            accentPaint.setColor(flash ? Color.parseColor("#60A5FA")
                    : Color.argb(130, 147, 197, 253));
            canvas.drawRoundRect(tmpRect, 18f * d, 18f * d, accentPaint);
            accentPaint.setStyle(Paint.Style.FILL);

            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setTextSize(12.5f * d);
            textPaint.setColor(Color.parseColor("#93C5FD"));
            String title = errorText != null && !errorText.isEmpty()
                    ? "隔空音量 · 异常"
                    : "隔空音量 · " + (pointing ? "食指转动中" : (handPresent ? "检测到手" : "监听中"));
            canvas.drawText(title, 16f * d, 22f * d, textPaint);

            textPaint.setTextSize(30f * d);
            textPaint.setColor(Color.WHITE);
            String big = "音量 " + volumeIndex + " / " + volumeMax;
            canvas.drawText(big, 16f * d, 58f * d, textPaint);

            textPaint.setTextSize(12f * d);
            textPaint.setColor(Color.parseColor("#CBD5E1"));
            String sub;
            if (errorText != null && !errorText.isEmpty()) {
                sub = errorText;
            } else if (flash && lastStepText != null && !lastStepText.isEmpty()) {
                sub = lastStepText + " · 约 1 圈一档";
            } else {
                sub = "顺时针 + / 逆时针 − · 约 1 圈一档";
            }
            if (sub.length() > 22) sub = sub.substring(0, 22) + "…";
            canvas.drawText(sub, 16f * d, 82f * d, textPaint);

            // 下一档进度条
            float left = 16f * d, right = w - 16f * d;
            float top = 96f * d, bottom = 106f * d;
            barPaint.setColor(Color.argb(90, 148, 163, 184));
            tmpRect.set(left, top, right, bottom);
            canvas.drawRoundRect(tmpRect, 5f * d, 5f * d, barPaint);
            float prog = Math.max(-1f, Math.min(1f, uiAccumRad / STEP_RAD));
            if (Math.abs(prog) > 0.02f) {
                barPaint.setColor(prog >= 0 ? Color.parseColor("#2B6BFF")
                        : Color.parseColor("#F59E0B"));
                float mid = (left + right) / 2f;
                if (prog > 0) {
                    tmpRect.set(mid, top, mid + (right - mid) * prog, bottom);
                } else {
                    tmpRect.set(mid + (mid - left) * prog, top, mid, bottom);
                }
                canvas.drawRoundRect(tmpRect, 5f * d, 5f * d, barPaint);
            }
            canvas.drawLine((left + right) / 2f, top - 3f * d,
                    (left + right) / 2f, bottom + 3f * d, accentPaint);
            barPaint.setColor(Color.parseColor("#60A5FA"));

            textPaint.setTextSize(11f * d);
            textPaint.setColor(Color.parseColor("#64748B"));
            String foot = String.format(Locale.US, "下一档 %+.0f%% · 静默调音量",
                    prog * 100f);
            canvas.drawText(foot, 16f * d, 128f * d, textPaint);

            if (flash || Math.abs(prog) > 0.02f) {
                postInvalidateDelayed(60);
            }
        }
    }
}
