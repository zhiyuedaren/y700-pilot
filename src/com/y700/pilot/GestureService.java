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
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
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
import android.view.KeyEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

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
 * 隔空手势前台服务（camera FGS）：在 B 站等其它 App 前台播放时后台识别 OK 手势，
 * 触发系统媒体键 KEYCODE_MEDIA_PLAY_PAUSE，并用悬浮小窗显示当前识别状态。
 */
public class GestureService extends Service {
    private static final String TAG = "PilotGestureSvc";
    private static final String CHANNEL_ID = "pilot_gesture";
    private static final int NOTIF_ID = 7301;
    private static final String MODEL_ASSET = "hand_landmarker.task";
    private static final int PREFERRED_W = 1280;
    private static final int PREFERRED_H = 720;
    private static final long OK_HOLD_MS = 600L;
    private static final long TRIGGER_COOLDOWN_MS = 1500L;
    private static final long INFER_MIN_INTERVAL_MS = 45L;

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

    private long okSinceMs = -1L;
    private long lastTriggerMs = 0L;
    private boolean armed = true;
    private int triggerCount = 0;
    private String lastTriggerText = "--";
    private volatile boolean handPresent = false;
    private volatile boolean okNow = false;
    private volatile String okDetail = "未检测到手";
    private volatile String handLabel = "";
    private volatile String visionMode = "全幅";
    private long lastUiMs;

    private TextView overlayView;
    private WindowManager windowManager;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "GestureService onCreate");
        uiHandler = new Handler(getMainLooper());
        createChannel();
        setupOverlay();
        startEngine();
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
                .setContentText("OK 手势 = 播放 / 暂停")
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
        ch.setDescription("隔空手势前台相机服务");
        nm.createNotificationChannel(ch);
    }

    private void setupOverlay() {
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) return;
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "No SYSTEM_ALERT_WINDOW permission; overlay disabled");
            return;
        }
        try {
            overlayView = new TextView(this);
            overlayView.setTextColor(Color.WHITE);
            overlayView.setTextSize(13f);
            overlayView.setLineSpacing(0f, 1.12f);
            overlayView.setPadding(dp(14), dp(8), dp(14), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(205, 15, 23, 42));
            bg.setCornerRadius(dp(16));
            bg.setStroke(dp(1), Color.argb(160, 255, 255, 255));
            overlayView.setBackground(bg);
            overlayView.setText("隔空手势启动中…");

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = dp(18);
            lp.y = dp(96);
            windowManager.addView(overlayView, lp);
            Log.i(TAG, "Overlay added");
        } catch (Throwable t) {
            Log.e(TAG, "setupOverlay failed", t);
            overlayView = null;
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void startEngine() {
        if (initialized) return;
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            modelError = "无相机权限";
            Log.e(TAG, modelError);
            updateOverlay();
            return;
        }
        initialized = true;
        running = true;
        cameraThread = new HandlerThread("pilot-gesture-svc");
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
            BaseOptions base = BaseOptions.builder()
                    .setModelAssetPath(MODEL_ASSET)
                    .build();
            HandLandmarker.HandLandmarkerOptions opts =
                    HandLandmarker.HandLandmarkerOptions.builder()
                            .setBaseOptions(base)
                            .setRunningMode(RunningMode.IMAGE)
                            .setNumHands(1)
                            .setMinHandDetectionConfidence(0.35f)
                            .setMinHandPresenceConfidence(0.5f)
                            .setMinTrackingConfidence(0.5f)
                            .build();
            handLandmarker = HandLandmarker.createFromOptions(getApplicationContext(), opts);
            modelReady = true;
            Log.i(TAG, "Model loaded in " + (SystemClock.uptimeMillis() - t0) + "ms");
        } catch (Throwable t) {
            modelError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.e(TAG, "Model load failed", t);
        }
    }

    private void openCamera() {
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            cameraId = findFrontCameraId(cm);
            if (cameraId == null) {
                modelError = "未找到前置摄像头";
                updateOverlay();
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
                    camera.close();
                    if (cameraDevice == camera) cameraDevice = null;
                }
            }, cameraHandler);
        } catch (Throwable t) {
            modelError = "相机打开失败: " + t.getMessage();
            Log.e(TAG, "openCamera failed", t);
            updateOverlay();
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
                new Size(1280, 720), new Size(1920, 1080),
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
                        updateOverlay();
                    } catch (Throwable t) {
                        modelError = "启动采集失败: " + t.getMessage();
                        Log.e(TAG, "startRepeating failed", t);
                        updateOverlay();
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    modelError = "相机会话配置失败";
                    Log.e(TAG, "capture session configure failed");
                    updateOverlay();
                }
            }, cameraHandler);
        } catch (Throwable t) {
            modelError = "创建采集会话失败: " + t.getMessage();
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
            handLabel = "";
            boolean okFrame = false;
            float ratio2d = 99f;
            float ratio3d = 99f;
            String handPos = "";
            if (det != null) {
                handLabel = det.label;
                List<NormalizedLandmark> lm = det.lm;
                if (lm != null && lm.size() >= 21) {
                    okFrame = evaluateOk(lm, det.rw, det.rh);
                    ratio2d = tipDistanceRatio(lm, det.rw, det.rh);
                    if (det.world != null && det.world.size() >= 21) {
                        boolean ok3d = evaluateOkWorld(det.world);
                        ratio3d = tipDistanceRatioWorld(det.world);
                        if (ok3d) okFrame = true;
                    }
                    float minX = 9f, maxX = -9f, minY = 9f, maxY = -9f;
                    for (NormalizedLandmark p : lm) {
                        float fx = det.rx + p.x() * det.rw;
                        float fy = det.ry + p.y() * det.rh;
                        if (fx < minX) minX = fx;
                        if (fx > maxX) maxX = fx;
                        if (fy < minY) minY = fy;
                        if (fy > maxY) maxY = fy;
                    }
                    handPos = String.format(Locale.US, " pos=(%.2f,%.2f) size=(%.2f,%.2f)",
                            (minX + maxX) / 2f / imgW, (minY + maxY) / 2f / imgH,
                            (maxX - minX) / imgW, (maxY - minY) / imgH);
                }
            }
            updateGestureState(okFrame, now);
            updateFps(now);
            debugLog(now, ratio2d, ratio3d, okFrame, handPos, det != null ? det.source : "-");
            maybeUpdateOverlay();
        } catch (Throwable t) {
            Log.e(TAG, "frame processing failed", t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private Detection detectForFrame(long now, int imgW, int imgH) {
        Detection det = null;
        if (trackBox != null && now - lastTrackSeenMs <= 700L) {
            int[] c = computeTrackCrop(trackBox, imgW, imgH);
            det = detectRegion(c[0], c[1], c[2], c[3]);
            if (det != null) {
                det.source = "track";
                updateTrack(det, now);
                visionMode = "跟踪";
                return det;
            }
            trackMisses++;
            if (trackMisses >= 2) {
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
        float cw = Math.max(box.width() * 2.4f, 260f);
        float ch = Math.max(box.height() * 2.0f, 360f);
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

    private void updateGestureState(boolean okFrame, long now) {
        okNow = okFrame;
        if (!okFrame) {
            okSinceMs = -1L;
            if (now - lastTriggerMs > TRIGGER_COOLDOWN_MS) armed = true;
            okDetail = handPresent ? "等待 OK" : "未检测到手";
            return;
        }
        if (okSinceMs < 0) okSinceMs = now;
        long held = now - okSinceMs;
        okDetail = "OK 保持 " + held + "ms";
        if (armed && held >= OK_HOLD_MS && now - lastTriggerMs >= TRIGGER_COOLDOWN_MS) {
            armed = false;
            lastTriggerMs = now;
            triggerCount++;
            lastTriggerText = formatTime(System.currentTimeMillis());
            Log.i(TAG, "=== OK TRIGGER #" + triggerCount + " ===");
            okDetail = "已触发 #" + triggerCount;
            dispatchPlayPause();
        }
    }

    private void dispatchPlayPause() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            long t = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0));
            Log.i(TAG, "Media key dispatched via AudioManager");
            return;
        } catch (Throwable t) {
            Log.w(TAG, "AudioManager dispatch failed: " + t);
        }
    }

    private float tipDistanceRatio(List<NormalizedLandmark> lm, int w, int h) {
        float palm = Math.max(1f, Math.max(dist(lm, 0, 9, w, h), dist(lm, 0, 5, w, h)));
        return dist(lm, 4, 8, w, h) / palm;
    }

    private boolean evaluateOk(List<NormalizedLandmark> lm, int w, int h) {
        float palm = Math.max(1f, Math.max(dist(lm, 0, 9, w, h), dist(lm, 0, 5, w, h)));
        if (dist(lm, 4, 8, w, h) > palm * 0.55f) return false;
        return fingerExtended(lm, 12, 10, 9, w, h, palm)
                && fingerExtended(lm, 16, 14, 13, w, h, palm)
                && fingerExtended(lm, 20, 18, 17, w, h, palm);
    }

    private boolean fingerExtended(List<NormalizedLandmark> lm, int tip, int pip, int mcp,
                                   int w, int h, float palm) {
        float dTip = dist(lm, 0, tip, w, h);
        float dPip = dist(lm, 0, pip, w, h);
        float dMcp = dist(lm, 0, mcp, w, h);
        return dTip > dPip * 1.06f && dTip > dMcp * 1.20f && dTip > palm * 1.15f;
    }

    private static float dist(List<NormalizedLandmark> lm, int a, int b, int w, int h) {
        NormalizedLandmark pa = lm.get(a);
        NormalizedLandmark pb = lm.get(b);
        float dx = (pa.x() - pb.x()) * w;
        float dy = (pa.y() - pb.y()) * h;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private boolean evaluateOkWorld(List<Landmark> lm) {
        float palm = Math.max(1e-4f, Math.max(dist3(lm, 0, 9), dist3(lm, 0, 5)));
        if (dist3(lm, 4, 8) > palm * 0.58f) return false;
        return fingerExtendedWorld(lm, 12, 10, 9, palm)
                && fingerExtendedWorld(lm, 16, 14, 13, palm)
                && fingerExtendedWorld(lm, 20, 18, 17, palm);
    }

    private boolean fingerExtendedWorld(List<Landmark> lm, int tip, int pip, int mcp, float palm) {
        float dTip = dist3(lm, 0, tip);
        float dPip = dist3(lm, 0, pip);
        float dMcp = dist3(lm, 0, mcp);
        return dTip > dPip * 1.03f && dTip > dMcp * 1.12f && dTip > palm * 1.05f;
    }

    private float tipDistanceRatioWorld(List<Landmark> lm) {
        float palm = Math.max(1e-4f, Math.max(dist3(lm, 0, 9), dist3(lm, 0, 5)));
        return dist3(lm, 4, 8) / palm;
    }

    private static float dist3(List<Landmark> lm, int a, int b) {
        Landmark pa = lm.get(a);
        Landmark pb = lm.get(b);
        float dx = pa.x() - pb.x();
        float dy = pa.y() - pb.y();
        float dz = pa.z() - pb.z();
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static String formatTime(long ms) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm:ss");
        return f.format(new java.util.Date(ms));
    }

    private void maybeUpdateOverlay() {
        long now = SystemClock.uptimeMillis();
        if (now - lastUiMs < 180) return;
        lastUiMs = now;
        updateOverlay();
    }

    private void updateOverlay() {
        if (uiHandler == null) return;
        uiHandler.post(new Runnable() {
            @Override public void run() {
                if (overlayView == null) return;
                if (modelError != null) {
                    overlayView.setText("隔空手势错误: " + modelError);
                    overlayView.setTextColor(Color.parseColor("#FCA5A5"));
                    return;
                }
                int color = !handPresent ? Color.parseColor("#CBD5E1")
                        : (okNow ? Color.parseColor("#93C5FD") : Color.parseColor("#86EFAC"));
                overlayView.setTextColor(color);
                String l1 = "隔空手势 · " + visionMode
                        + (okNow ? " · OK" : (handPresent ? " · 手" : " · 等待"));
                String l2 = "手: " + (handPresent ? handLabel : "—")
                        + "  " + okDetail;
                String l3 = "触发 " + triggerCount
                        + (triggerCount > 0 ? " · 最近 " + lastTriggerText : "");
                overlayView.setText(l1 + "\n" + l2 + "\n" + l3);
            }
        });
    }

    private void debugLog(long now, float ratio2d, float ratio3d, boolean okFrame,
                          String handPos, String source) {
        if (now - lastDebugLogMs < 500) return;
        lastDebugLogMs = now;
        if (!handPresent) {
            Log.i(TAG, "frame: no hand, mode=" + visionMode
                    + ", fps=" + String.format(Locale.US, "%.1f", fps)
                    + ", cost=" + lastInferCostMs + "ms");
        } else {
            Log.i(TAG, "frame: hand=1 " + handLabel + " ok=" + okFrame
                    + " tip2d=" + String.format(Locale.US, "%.2f", ratio2d)
                    + " tip3d=" + String.format(Locale.US, "%.2f", ratio3d)
                    + handPos + " src=" + source + " mode=" + visionMode
                    + " fps=" + String.format(Locale.US, "%.1f", fps)
                    + " cost=" + lastInferCostMs + "ms");
        }
    }
    private long lastDebugLogMs;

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
        Log.i(TAG, "GestureService onDestroy");
        running = false;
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
}
