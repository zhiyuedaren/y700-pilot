package com.y700.pilot;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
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
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.ContextThemeWrapper;
import android.view.MotionEvent;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 隔空音量实验页：
 * - 只伸出食指，以食指指根（MCP）为轴，像表针/旋钮一样在画面上顺时针/逆时针转动；
 * - 累计转动约 26° 触发一档媒体音量：顺时针 +1，逆时针 −1，直接调用 AudioManager 调媒体音量并弹系统音量条；
 * - 右上角显示摆正后的自拍预览与手部骨架，中央圆盘显示当前指向与下一档进度。
 */
public class GestureVolumeActivity extends Activity {
    private static final String TAG = "PilotVolume";
    private static final String MODEL_ASSET = "hand_landmarker.task";
    private static final int REQ_CAMERA = 7003;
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

    private VolumeView volumeView;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private volatile boolean running;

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
    private volatile float fps;
    private long lastInferCostMs;

    // 音量旋转手势状态（仅在相机线程访问）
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
    private volatile float uiDeltaRad = 0f;
    private volatile int volumeIndex = 0;
    private volatile int volumeMax = 15;
    private volatile String lastStepText = "等待手势";
    private volatile String toastText = "";
    private volatile long lastTriggerAtMs = 0L;
    private volatile String errorText = "";
    private volatile String handLabel = "";
    private volatile String visionMode = "全幅";
    private volatile String debugText = "";
    private volatile Bitmap debugPreview;
    private volatile float[] debugPts; // 21 个点的 frame 像素坐标 [x0,y0,x1,y1...]，供右上角预览画骨架
    private long lastUiPostMs;
    private long lastDebugLogMs;
    private volatile boolean resumed = false;
    private final Runnable startLocalAfterService = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            errorText = "";
            refreshVolume();
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                startSession();
            } else {
                errorText = "需要相机权限";
            }
            if (volumeView != null) volumeView.invalidate();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        refreshVolume();
        volumeView = new VolumeView(new ContextThemeWrapper(this, android.R.style.Theme_Material_Light_NoActionBar));
        setContentView(volumeView);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (volumeView != null) volumeView.removeCallbacks(startLocalAfterService);
        if (GestureVolumeService.isRunning()) {
            // 从 B 站等页面返回实验页：停掉后台服务后再恢复页内预览
            stopService(new Intent(this, GestureVolumeService.class));
            errorText = "正在停止后台音量服务…";
            if (volumeView != null) volumeView.invalidate();
            if (volumeView != null) volumeView.postDelayed(startLocalAfterService, 1000);
            return;
        }
        refreshVolume();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startSession();
        } else {
            errorText = "需要相机权限";
            volumeView.invalidate();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startSession();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (volumeView != null) volumeView.removeCallbacks(startLocalAfterService);
        super.onPause();
        stopSession();
    }

    /** 释放页内相机后转入后台前台服务，并打开 B 站做实际播放音量测试。 */
    private void startBackgroundMode() {
        if (GestureVolumeService.isRunning()) return;
        stopSession();
        try {
            Intent svc = new Intent(this, GestureVolumeService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
            Log.i(TAG, "GestureVolumeService starting");
        } catch (Throwable t) {
            errorText = "启动后台服务失败: " + t.getMessage();
            Log.e(TAG, "start service failed", t);
            if (volumeView != null) volumeView.invalidate();
            return;
        }
        Intent bili = getPackageManager().getLaunchIntentForPackage("tv.danmaku.bili");
        if (bili == null) {
            bili = getPackageManager().getLaunchIntentForPackage("tv.danmaku.bilibilihd");
        }
        if (bili != null) {
            try {
                bili.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(bili);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "launch bili failed", t);
            }
        }
        moveTaskToBack(true);
    }

    private void refreshVolume() {
        try {
            volumeMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            volumeIndex = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        } catch (Throwable t) {
            Log.w(TAG, "refreshVolume failed", t);
        }
    }

    private void startSession() {
        if (running) return;
        running = true;
        modelReady = false;
        modelError = null;
        errorText = "";
        handPresent = false;
        pointing = false;
        gestureActive = false;
        accumRad = 0f;
        uiAccumRad = 0f;
        lastStepText = "等待手势";
        cameraThread = new HandlerThread("pilot-volume-camera");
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
            Log.e(TAG, "Model load failed", t);
            errorText = modelError;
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
                    camera.close();
                    if (cameraDevice == camera) cameraDevice = null;
                }
                @Override public void onError(CameraDevice camera, int error) {
                    Log.e(TAG, "Camera error " + error);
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
            debugPreview = bmp;

            handPresent = det != null;
            handLabel = "";
            boolean isPointing = false;
            boolean indexExtended = false;
            float vxUser = 0f, vyUser = 0f;
            float vecPalm = 0f;
            float angleDeg = 0f;
            float accumDeg = 0f;
            float deltaDeg = 0f;
            String detail = "未检测到手";

            if (det != null) {
                handLabel = det.label;
                List<NormalizedLandmark> lm = det.lm;
                if (lm != null && lm.size() >= 21) {
                    boolean p2d = evaluatePointing2d(lm, det.rw, det.rh);
                    boolean p3d = det.world != null && det.world.size() >= 21
                            && evaluatePointingWorld(det.world);
                    isPointing = p2d || p3d;

                    float[] pts = new float[42];
                    for (int i = 0; i < 21; i++) {
                        NormalizedLandmark p = lm.get(i);
                        pts[i * 2] = det.rx + p.x() * det.rw;
                        pts[i * 2 + 1] = det.ry + p.y() * det.rh;
                    }
                    debugPts = pts;

                    // 食指指根(5) -> 食指尖(8) 的向量。
                    // 预览映射：屏幕 x = frame y，屏幕 y = frame x（自上而下），
                    // 因此预览平面内顺时针 = atan2 增大。
                    float dxFrame = pts[8 * 2] - pts[5 * 2];
                    float dyFrame = pts[8 * 2 + 1] - pts[5 * 2 + 1];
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
                    angleDeg = (float) Math.toDegrees(Math.atan2(vyUser, vxUser));
                    detail = String.format(Locale.US, "vec=%.1fpx/%.2fpalm", len, len / palm);
                    if (isPointing && len < palm * 0.35f) {
                        isPointing = false;
                        detail += " 太短";
                    }
                }
            }

            pointing = isPointing;
            updateVolumeRotation(isPointing, indexExtended, vecPalm, vxUser, vyUser, now);
            uiAngleRad = (float) Math.atan2(vyUser, vxUser);
            uiAccumRad = accumRad;
            accumDeg = (float) Math.toDegrees(accumRad);
            deltaDeg = (float) Math.toDegrees(uiDeltaRad);
            debugText = String.format(Locale.US,
                    "angle=%.1f° accum=%.1f°/%.0f° delta=%.2f° dir=%d ext=%s %s",
                    angleDeg, accumDeg, Math.toDegrees(STEP_RAD), deltaDeg,
                    lastDirection, indexExtended, detail);
            updateFps(now);
            debugLog(now, isPointing, angleDeg, accumDeg, det);
            maybePostUi();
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
        uiDeltaRad = 0f;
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
            boolean handVisible = handPresent;
            long grace = handVisible ? POINT_RELEASE_GRACE_MS : 400L;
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
            uiDeltaRad = 0f;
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
        uiDeltaRad = delta;

        if (Math.abs(delta) > MAX_FRAME_DELTA_RAD) {
            // 检测跳变（换手/跟踪抖动），不累计，直接跟上新角度
            Log.w(TAG, "angle jump ignored delta="
                    + String.format(Locale.US, "%.1f°", Math.toDegrees(delta)));
            return;
        }
        if (Math.abs(delta) < 0.012f) {
            // 手停住：轻微衰减，避免小抖动长期累积误触发
            accumRad *= 0.93f;
        } else {
            float eff = Math.copySign(
                    Math.max(0f, Math.abs(delta) - NOISE_EPS_RAD), delta);
            accumRad += eff;
            float cap = STEP_RAD * 3f;
            if (accumRad > cap) accumRad = cap;
            if (accumRad < -cap) accumRad = -cap;
            if (Math.abs(delta) > 0.02f) {
                lastDirection = delta > 0 ? 1 : -1;
            }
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
            // flags=0：不弹系统音量条，避免投屏/外接屏输出时系统 UI 导致整个画面变暗；
            // 由本页（后续是 App 自己的悬浮数字反馈）显示当前音量数值。
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    dir > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    0);
            int after = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            volumeMax = max;
            volumeIndex = after;
            String sign = dir > 0 ? "+" : "−";
            if (after == before) {
                String edge = (dir > 0 && after >= max) ? "已最大" : "已最小";
                lastStepText = sign + " 音量" + edge + " " + after + " / " + max
                        + "  #" + triggerCount;
                toastText = "音量已" + (dir > 0 && after >= max ? "最大" : "最小")
                        + "  " + after + " / " + max;
            } else {
                lastStepText = sign + " " + before + " → " + after + " / " + max
                        + "  #" + triggerCount;
                toastText = "音量 " + after + " / " + max;
            }
            Log.i(TAG, "=== VOLUME STEP #" + triggerCount + " " + sign
                    + " before=" + before + " after=" + after + " max=" + max
                    + " flags=0(no system UI) ===");
        } catch (Throwable t) {
            lastStepText = "音量调节失败: " + t;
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
                visionMode = "跟踪";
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
            visionMode = "全幅";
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
                        visionMode = "分块";
                        return det;
                    }
                }
            }
        }
        visionMode = "全幅";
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

    private void maybePostUi() {
        long now = SystemClock.uptimeMillis();
        if (now - lastUiPostMs < 60) return;
        lastUiPostMs = now;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (volumeView != null) volumeView.invalidate();
            }
        });
    }

    private void debugLog(long now, boolean isPointing, float angleDeg, float accumDeg,
                          Detection det) {
        if (now - lastDebugLogMs < 300) return;
        lastDebugLogMs = now;
        if (det == null) {
            Log.i(TAG, "frame: no hand, mode=" + visionMode
                    + ", fps=" + String.format(Locale.US, "%.1f", fps)
                    + ", cost=" + lastInferCostMs + "ms");
        } else {
            Log.i(TAG, "frame: hand=1 " + handLabel + " point=" + isPointing
                    + " angle=" + String.format(Locale.US, "%.1f°", angleDeg)
                    + " accum=" + String.format(Locale.US, "%.1f°", accumDeg)
                    + " vol=" + volumeIndex + "/" + volumeMax
                    + " " + debugText
                    + " src=" + det.source + " mode=" + visionMode
                    + " fps=" + String.format(Locale.US, "%.1f", fps)
                    + " cost=" + lastInferCostMs + "ms");
        }
    }

    // ===== 指向手势判定（与光标实验一致：只伸食指，其余三指弯曲） =====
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

    private void stopSession() {
        if (!running && cameraHandler == null) return;
        running = false;
        final Handler h = cameraHandler;
        final HandlerThread t = cameraThread;
        cameraHandler = null;
        cameraThread = null;
        if (h != null) {
            final CountDownLatch latch = new CountDownLatch(1);
            boolean posted = h.post(new Runnable() {
                @Override public void run() {
                    try {
                        closeCamera();
                        if (handLandmarker != null) {
                            try { handLandmarker.close(); } catch (Throwable ignored) { }
                            handLandmarker = null;
                        }
                        modelReady = false;
                    } finally {
                        latch.countDown();
                    }
                }
            });
            if (posted) {
                try { latch.await(900, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
            } else {
                closeCamera();
            }
        } else {
            closeCamera();
        }
        if (t != null) {
            try { t.quitSafely(); } catch (Throwable ignored) { }
        }
        frameBitmap = null;
        pixelBuffer = null;
        cropBitmap = null;
        cropCanvas = null;
        trackBox = null;
        trackMisses = 0;
        frameSeq = 0;
        gestureActive = false;
        accumRad = 0f;
        uiAccumRad = 0f;
        pointing = false;
        handPresent = false;
        fps = 0f;
        fpsFrameCount = 0;
        fpsWindowStart = 0;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (volumeView != null) volumeView.invalidate();
            }
        });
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

    /**
     * 全屏实验画布：中央旋转圆盘 + 左侧音量 + 右上角预览/骨架 + 状态条。
     */
    private class VolumeView extends View {
        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                return backBtnRect.contains(event.getX(), event.getY())
                        || super.onTouchEvent(event);
            }
            if (event.getAction() == MotionEvent.ACTION_UP) {
                if (backBtnRect.contains(event.getX(), event.getY())) {
                    startBackgroundMode();
                    return true;
                }
            }
            return super.onTouchEvent(event);
        }

        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint panelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bonePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint indexPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF tmpRect = new RectF();
        private final RectF backBtnRect = new RectF();

        VolumeView(Context context) {
            super(context);
            bgPaint.setColor(Color.parseColor("#0B1220"));
            panelPaint.setColor(Color.argb(210, 15, 23, 42));
            linePaint.setColor(Color.argb(70, 148, 163, 184));
            linePaint.setStyle(Paint.Style.STROKE);
            textPaint.setColor(Color.parseColor("#E2E8F0"));
            textPaint.setTextAlign(Paint.Align.LEFT);
            accentPaint.setColor(Color.parseColor("#2B6BFF"));
            barPaint.setColor(Color.parseColor("#60A5FA"));
            bonePaint.setColor(Color.argb(170, 125, 211, 252));
            bonePaint.setStyle(Paint.Style.STROKE);
            bonePaint.setStrokeCap(Paint.Cap.ROUND);
            indexPaint.setColor(Color.parseColor("#FDE047"));
            indexPaint.setStyle(Paint.Style.STROKE);
            indexPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        private void drawPill(Canvas canvas, float x, float y, String text, float sizeDp, int color) {
            float d = getResources().getDisplayMetrics().density;
            textPaint.setTextSize(sizeDp * d);
            textPaint.setColor(color);
            textPaint.setTextAlign(Paint.Align.LEFT);
            float tw = textPaint.measureText(text);
            float pad = 14f * d;
            float h = 42f * d;
            tmpRect.set(x, y, x + tw + pad * 2, y + h);
            panelPaint.setColor(Color.argb(170, 15, 23, 42));
            canvas.drawRoundRect(tmpRect, 18f * d, 18f * d, panelPaint);
            canvas.drawText(text, x + pad, y + h * 0.68f, textPaint);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            float d = getResources().getDisplayMetrics().density;
            canvas.drawRect(0, 0, w, h, bgPaint);

            drawPill(canvas, 26f * d, 24f * d,
                    "隔空音量实验 · 只伸食指绕指根画圈：顺时针 + / 逆时针 − · 约 1 圈一档",
                    19f, Color.parseColor("#E2E8F0"));
            if (errorText != null && !errorText.isEmpty()) {
                drawPill(canvas, 26f * d, 76f * d, "错误: " + errorText, 16f,
                        Color.parseColor("#FCA5A5"));
            }

            float cx = w * 0.5f;
            float cy = h * 0.53f;
            float R = Math.min(w, h) * 0.245f;

            // 圆盘底与刻度
            panelPaint.setColor(Color.argb(220, 15, 27, 51));
            canvas.drawCircle(cx, cy, R, panelPaint);
            linePaint.setStrokeWidth(4f * d);
            linePaint.setColor(Color.argb(70, 148, 163, 184));
            canvas.drawCircle(cx, cy, R, linePaint);
            linePaint.setStrokeWidth(2f * d);
            linePaint.setColor(Color.argb(45, 148, 163, 184));
            canvas.drawCircle(cx, cy, R * 0.62f, linePaint);
            canvas.drawCircle(cx, cy, R * 0.28f, linePaint);
            for (int i = 0; i < 12; i++) {
                double a = i * Math.PI / 6.0;
                float r0 = R * (i % 3 == 0 ? 0.86f : 0.92f);
                canvas.drawLine(cx + (float) Math.cos(a) * r0, cy + (float) Math.sin(a) * r0,
                        cx + (float) Math.cos(a) * R * 0.98f,
                        cy + (float) Math.sin(a) * R * 0.98f, linePaint);
            }
            linePaint.setStrokeWidth(4f * d);
            linePaint.setColor(Color.argb(70, 148, 163, 184));

            // 下一档累计进度：以顶部为起点，顺时针正 / 逆时针负
            float prog = Math.max(-1f, Math.min(1f, uiAccumRad / STEP_RAD));
            if (Math.abs(prog) > 0.02f) {
                accentPaint.setStyle(Paint.Style.STROKE);
                accentPaint.setStrokeWidth(18f * d);
                accentPaint.setStrokeCap(Paint.Cap.ROUND);
                accentPaint.setColor(prog >= 0 ? Color.parseColor("#2B6BFF")
                        : Color.parseColor("#F59E0B"));
                tmpRect.set(cx - R * 0.80f, cy - R * 0.80f, cx + R * 0.80f, cy + R * 0.80f);
                canvas.drawArc(tmpRect, -90f, prog * 120f, false, accentPaint);
            }

            // 当前食指指向指针
            float ang = uiAngleRad;
            float dirX = (float) Math.cos(ang);
            float dirY = (float) Math.sin(ang);
            accentPaint.setStyle(Paint.Style.STROKE);
            accentPaint.setStrokeWidth(12f * d);
            accentPaint.setStrokeCap(Paint.Cap.ROUND);
            accentPaint.setColor(pointing ? Color.parseColor("#93C5FD")
                    : Color.argb(90, 148, 163, 184));
            canvas.drawLine(cx + dirX * R * 0.12f, cy + dirY * R * 0.12f,
                    cx + dirX * R * 0.82f, cy + dirY * R * 0.82f, accentPaint);
            accentPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx + dirX * R * 0.82f, cy + dirY * R * 0.82f, 16f * d, accentPaint);
            canvas.drawCircle(cx, cy, 12f * d, accentPaint);

            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(23f * d);
            textPaint.setColor(Color.parseColor("#E2E8F0"));
            String dirLabel;
            if (!pointing) dirLabel = "伸出食指并转动";
            else if (prog > 0.04f) dirLabel = "↻ 顺时针：音量 +";
            else if (prog < -0.04f) dirLabel = "↺ 逆时针：音量 −";
            else dirLabel = "保持食指指向，开始画圈";
            canvas.drawText(dirLabel, cx, cy - R * 0.22f, textPaint);
            textPaint.setTextSize(17f * d);
            textPaint.setColor(Color.parseColor("#93C5FD"));
            String progLabel = String.format(Locale.US, "下一档进度 %+.0f%% · 累计 %+.0f° / ±%.0f°",
                    prog * 100f, Math.toDegrees(uiAccumRad), Math.toDegrees(STEP_RAD));
            canvas.drawText(progLabel, cx, cy + R * 0.30f, textPaint);
            textPaint.setTextSize(15f * d);
            textPaint.setColor(Color.parseColor("#64748B"));
            canvas.drawText("顺时针转一圈 → +1 档    ·    逆时针转一圈 → −1 档", cx, cy + R * 0.42f, textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);

            // 左侧媒体音量卡片
            float cardW = Math.min(w * 0.23f, 330f * d);
            float cardH = 220f * d;
            float cardX = 40f * d;
            float cardY = cy - cardH * 0.5f;
            tmpRect.set(cardX, cardY, cardX + cardW, cardY + cardH);
            panelPaint.setColor(Color.argb(220, 15, 27, 51));
            canvas.drawRoundRect(tmpRect, 22f * d, 22f * d, panelPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setTextSize(16f * d);
            textPaint.setColor(Color.parseColor("#93C5FD"));
            canvas.drawText("媒体音量", cardX + 22f * d, cardY + 34f * d, textPaint);
            textPaint.setTextSize(40f * d);
            textPaint.setColor(Color.WHITE);
            canvas.drawText(volumeIndex + " / " + volumeMax,
                    cardX + 22f * d, cardY + 88f * d, textPaint);
            int maxBar = Math.max(1, volumeMax);
            float barLeft = cardX + 22f * d;
            float barRight = cardX + cardW - 22f * d;
            float barW = (barRight - barLeft) / maxBar;
            float barTop = cardY + 112f * d;
            float barBottom = cardY + 148f * d;
            for (int i = 0; i < maxBar; i++) {
                barPaint.setColor(i < volumeIndex ? Color.parseColor("#2B6BFF")
                        : Color.argb(70, 148, 163, 184));
                float bx0 = barLeft + i * barW + 2f * d;
                float bx1 = barLeft + (i + 1) * barW - 2f * d;
                tmpRect.set(bx0, barTop, bx1, barBottom);
                canvas.drawRoundRect(tmpRect, 4f * d, 4f * d, barPaint);
            }
            textPaint.setTextSize(16f * d);
            textPaint.setColor(Color.parseColor("#CBD5E1"));
            canvas.drawText(lastStepText, cardX + 22f * d, cardY + 182f * d, textPaint);
            textPaint.setTextSize(14f * d);
            textPaint.setColor(Color.parseColor("#64748B"));
            canvas.drawText("已触发 " + triggerCount + " 次 · 不弹系统音量条",
                    cardX + 22f * d, cardY + 204f * d, textPaint);

            // 右上角预览 + 骨架
            Bitmap prev = debugPreview;
            float pw = Math.min(w * 0.25f, 380f * d);
            float ph = pw * 0.5625f;
            float px0 = w - pw - 40f * d;
            float py0 = 86f * d;
            tmpRect.set(px0, py0, px0 + pw, py0 + ph);
            panelPaint.setColor(Color.argb(235, 15, 23, 42));
            canvas.drawRoundRect(tmpRect, 16f * d, 16f * d, panelPaint);
            canvas.save();
            canvas.clipRect(tmpRect);
            if (prev != null) {
                Matrix m = new Matrix();
                m.setValues(new float[]{
                        0f, pw / prev.getHeight(), px0,
                        ph / prev.getWidth(), 0f, py0,
                        0f, 0f, 1f
                });
                canvas.drawBitmap(prev, m, null);
                float[] pts = debugPts;
                if (pts != null && pts.length >= 42) {
                    // 标准手部骨架连接
                    int[][] bones = {
                            {0,1},{1,2},{2,3},{3,4},
                            {0,5},{5,6},{6,7},{7,8},
                            {5,9},{9,10},{10,11},{11,12},
                            {9,13},{13,14},{14,15},{15,16},
                            {13,17},{17,18},{18,19},{19,20},{0,17}
                    };
                    bonePaint.setStrokeWidth(2.4f * d);
                    for (int[] b : bones) {
                        canvas.drawLine(
                                px0 + (pts[b[0] * 2 + 1] / prev.getHeight()) * pw,
                                py0 + (pts[b[0] * 2] / prev.getWidth()) * ph,
                                px0 + (pts[b[1] * 2 + 1] / prev.getHeight()) * pw,
                                py0 + (pts[b[1] * 2] / prev.getWidth()) * ph,
                                bonePaint);
                    }
                    // 食指指根 -> 指尖 高亮
                    indexPaint.setStrokeWidth(5f * d);
                    float x5 = px0 + (pts[5 * 2 + 1] / prev.getHeight()) * pw;
                    float y5 = py0 + (pts[5 * 2] / prev.getWidth()) * ph;
                    float x8 = px0 + (pts[8 * 2 + 1] / prev.getHeight()) * pw;
                    float y8 = py0 + (pts[8 * 2] / prev.getWidth()) * ph;
                    canvas.drawLine(x5, y5, x8, y8, indexPaint);
                    canvas.drawCircle(x8, y8, 5f * d, indexPaint);
                }
            }
            canvas.restore();
            linePaint.setStrokeWidth(3f * d);
            linePaint.setColor(Color.argb(120, 96, 165, 250));
            tmpRect.set(px0, py0, px0 + pw, py0 + ph);
            canvas.drawRoundRect(tmpRect, 16f * d, 16f * d, linePaint);
            linePaint.setColor(Color.argb(70, 148, 163, 184));
            linePaint.setStrokeWidth(4f * d);

            textPaint.setTextSize(14f * d);
            textPaint.setColor(Color.parseColor("#93C5FD"));
            canvas.drawText("右上角预览（屏幕方向）· 黄线 = 食指指根→指尖",
                    px0, py0 + ph + 24f * d, textPaint);

            // 底部状态条
            String status = "手: " + (handPresent ? handLabel : "未检测到")
                    + " · 食指伸直: " + (pointing ? "是" : "否")
                    + " · 角度 " + String.format(Locale.US, "%.0f°", Math.toDegrees(uiAngleRad))
                    + " · " + visionMode
                    + " · " + String.format(Locale.US, "%.1f", fps) + " fps";
            drawPill(canvas, 26f * d, h - 54f * d, status, 15f, Color.parseColor("#CBD5E1"));
            String dbg = debugText;
            if (dbg != null && !dbg.isEmpty()) {
                textPaint.setTextSize(13f * d);
                textPaint.setColor(Color.parseColor("#64748B"));
                canvas.drawText(dbg, 26f * d, h - 64f * d, textPaint);
            }

            // 右下角按钮：转入后台服务并打开 B 站
            float btnW2 = 270f * d;
            float btnH2 = 48f * d;
            backBtnRect.set(w - btnW2 - 40f * d, h - 54f * d - btnH2 - 14f * d,
                    w - 40f * d, h - 54f * d - 14f * d);
            accentPaint.setStyle(Paint.Style.FILL);
            accentPaint.setColor(Color.parseColor("#2B6BFF"));
            canvas.drawRoundRect(backBtnRect, 14f * d, 14f * d, accentPaint);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(16f * d);
            textPaint.setColor(Color.WHITE);
            canvas.drawText("后台运行 · 去控制 B 站", backBtnRect.centerX(),
                    backBtnRect.centerY() + 6f * d, textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);

            // 触发瞬间提示：只显示我们自己的数字音量，不依赖系统音量条
            long dt = SystemClock.uptimeMillis() - lastTriggerAtMs;
            if (lastTriggerAtMs > 0 && dt < 750) {
                float alpha = dt < 500 ? 1f : (1f - (dt - 500) / 250f);
                int a = Math.max(0, Math.min(255, Math.round(alpha * 255)));
                String toast = (toastText == null || toastText.isEmpty())
                        ? ("音量 " + volumeIndex + " / " + volumeMax) : toastText;
                textPaint.setTextAlign(Paint.Align.CENTER);
                textPaint.setTextSize(32f * d);
                textPaint.setColor(Color.argb(a, 255, 255, 255));
                float tw = textPaint.measureText(toast);
                tmpRect.set(cx - tw / 2 - 36f * d, cy - R - 92f * d,
                        cx + tw / 2 + 36f * d, cy - R - 26f * d);
                accentPaint.setStyle(Paint.Style.FILL);
                accentPaint.setColor(Color.argb((int) (a * 0.88), 43, 107, 255));
                canvas.drawRoundRect(tmpRect, 26f * d, 26f * d, accentPaint);
                canvas.drawText(toast, cx, cy - R - 46f * d, textPaint);
                textPaint.setTextAlign(Paint.Align.LEFT);
                invalidate();
            }
        }
    }
}
