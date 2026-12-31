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
import android.graphics.SurfaceTexture;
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
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 隔空手势最小 PoC：前置摄像头 + MediaPipe Hand Landmarker。
 * 第一版只识别 OK 手势，触发 播放/暂停（KEYCODE_MEDIA_PLAY_PAUSE = 85）。
 *
 * 进入方式：adb shell am start -n com.y700.pilot/.GestureTestActivity
 * 退出方式：返回键或退出按钮（退出即释放相机）。
 */
public class GestureTestActivity extends Activity {
    private static final String TAG = "PilotGesture";
    private static final String MODEL_ASSET = "hand_landmarker.task";
    private static final int REQ_CAMERA = 7001;

    private static final int PREFERRED_W = 1280;
    private static final int PREFERRED_H = 720;
    private static final long OK_HOLD_MS = 600L;
    private static final long TRIGGER_COOLDOWN_MS = 1500L;
    private static final long INFER_MIN_INTERVAL_MS = 45L;

    private FrameLayout root;
    private TextureView textureView;
    private GestureOverlay overlay;
    private TextView titleView;
    private TextView statsView;
    private TextView triggerView;

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private volatile boolean running;

    private String cameraId;
    private boolean frontCamera = true;
    private int sensorOrientation;
    private int imageRotation;
    private Size previewSize;
    private ImageReader imageReader;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private Surface previewSurface;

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
    private volatile String visionMode = "全幅";

    private long lastInferMs;
    private long fpsWindowStart;
    private int fpsFrameCount;
    private volatile float fps;
    private long lastInferCostMs;

    private long okSinceMs = -1L;
    private long lastTriggerMs = 0L;
    private boolean armed = true;
    private volatile int triggerCount = 0;
    private volatile String lastTriggerText = "--";
    private volatile boolean handPresent = false;
    private volatile boolean okNow = false;
    private volatile String okDetail = "";
    private volatile String handLabel = "";
    private long lastUiUpdateMs;
    private long lastDebugLogMs;
    private boolean launchServiceOnly;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        launchServiceOnly = getIntent() != null && getIntent().getBooleanExtra("bg", false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        setContentView(root);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0F172A"));

        textureView = new TextureView(this);
        textureView.setAlpha(0.55f);
        root.addView(textureView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        overlay = new GestureOverlay(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(14), dp(20), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(236, 255, 255, 255));
        bg.setCornerRadius(dp(18));
        panel.setBackground(bg);

        titleView = new TextView(this);
        titleView.setText("隔空手势测试 · OK = 播放/暂停");
        titleView.setTextColor(Color.parseColor("#1E3A8A"));
        titleView.setTextSize(20f);
        titleView.setGravity(Gravity.CENTER_VERTICAL);
        panel.addView(titleView);

        statsView = new TextView(this);
        statsView.setTextColor(Color.parseColor("#334155"));
        statsView.setTextSize(14f);
        statsView.setPadding(0, dp(6), 0, 0);
        statsView.setText("相机初始化中…");
        panel.addView(statsView);

        triggerView = new TextView(this);
        triggerView.setTextColor(Color.parseColor("#2B6BFF"));
        triggerView.setTextSize(16f);
        triggerView.setPadding(0, dp(6), 0, 0);
        triggerView.setText("触发次数 0 · 最近 --");
        panel.addView(triggerView);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        lp.setMargins(dp(16), 0, dp(16), dp(16));
        root.addView(panel, lp);

        View exit = new View(this);
        GradientDrawable exitBg = new GradientDrawable();
        exitBg.setColor(Color.argb(210, 255, 255, 255));
        exitBg.setCornerRadius(dp(16));
        exit.setBackground(exitBg);
        exit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        FrameLayout.LayoutParams exitLp = new FrameLayout.LayoutParams(dp(72), dp(40));
        exitLp.gravity = Gravity.TOP | Gravity.END;
        exitLp.setMargins(0, dp(16), dp(16), 0);
        root.addView(exit, exitLp);

        TextView exitText = new TextView(this);
        exitText.setText("退出");
        exitText.setTextColor(Color.parseColor("#1E3A8A"));
        exitText.setTextSize(14f);
        exitText.setGravity(Gravity.CENTER);
        root.addView(exitText, exitLp);
        exitText.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (launchServiceOnly) {
            startForegroundService(new Intent(this, GestureService.class));
            finish();
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            statsView.setText("需要相机权限：请允许后返回本页");
            return;
        }
        startSession();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopSession();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startSession();
        } else {
            statsView.setText("相机权限被拒绝，无法进行手势测试");
        }
    }

    private void startSession() {
        if (running) return;
        running = true;
        modelReady = false;
        modelError = null;
        cameraThread = new HandlerThread("pilot-gesture-camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                startCameraOnHandler(surface);
            }
            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                applyPreviewTransform();
            }
            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                if (previewSurface != null) {
                    previewSurface.release();
                    previewSurface = null;
                }
                return true;
            }
            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) { }
        });
        if (textureView.isAvailable() && textureView.getSurfaceTexture() != null) {
            startCameraOnHandler(textureView.getSurfaceTexture());
        }
    }

    private void startCameraOnHandler(final SurfaceTexture surfaceTexture) {
        final Handler h = cameraHandler;
        if (!running || h == null) return;
        h.post(new Runnable() {
            @Override public void run() {
                if (!running) return;
                if (handLandmarker == null && modelError == null) {
                    loadModel();
                }
                openCamera(surfaceTexture);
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

    private void openCamera(SurfaceTexture surfaceTexture) {
        try {
            cameraId = findFrontCameraId();
            if (cameraId == null) {
                modelError = "未找到前置摄像头";
                postUiStatus();
                return;
            }
            CameraCharacteristics ch = ((CameraManager) getSystemService(Context.CAMERA_SERVICE))
                    .getCameraCharacteristics(cameraId);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            frontCamera = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = so != null ? so : 270;
            int displayDeg = currentDisplayRotationDegrees();
            // MediaPipe 的 rotationDegrees 是顺时针角度；必须与上面预览旋转矩阵保持一致，
            // 否则送给模型的是横倒 90° 的图像，会让小目标（远距离/左手）识别明显变差。
            int displayRotation = getWindowManager().getDefaultDisplay().getRotation();
            if (displayRotation == Surface.ROTATION_90) imageRotation = 270;
            else if (displayRotation == Surface.ROTATION_270) imageRotation = 90;
            else if (displayRotation == Surface.ROTATION_180) imageRotation = 180;
            else imageRotation = 0;
            previewSize = chooseSize(ch);
            Log.i(TAG, "Camera " + cameraId + " front=" + frontCamera
                    + " sensorOrientation=" + sensorOrientation
                    + " displayDeg=" + displayDeg + " imageRotation=" + imageRotation
                    + " preview=" + previewSize);
            runOnUiThread(new Runnable() {
                @Override public void run() { applyPreviewTransform(); }
            });

            surfaceTexture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            if (previewSurface != null) previewSurface.release();
            previewSurface = new Surface(surfaceTexture);
            ((CameraManager) getSystemService(Context.CAMERA_SERVICE))
                    .openCamera(cameraId, new CameraDevice.StateCallback() {
                        @Override public void onOpened(CameraDevice camera) {
                            if (!running) {
                                camera.close();
                                return;
                            }
                            cameraDevice = camera;
                            createCaptureSession(camera);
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
            modelError = "相机打开失败: " + t.getClass().getSimpleName() + " " + t.getMessage();
            Log.e(TAG, "openCamera failed", t);
            postUiStatus();
        }
    }

    private String findFrontCameraId() throws CameraAccessException {
        CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        String fallback = null;
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            if (fallback == null) fallback = id;
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                return id;
            }
        }
        return null;
    }

    /** 把前置相机的原始横向预览旋转到与横屏 UI 一致的方向，避免人像看起来横着。 */
    private void applyPreviewTransform() {
        if (textureView == null || previewSize == null) return;
        int viewWidth = textureView.getWidth();
        int viewHeight = textureView.getHeight();
        if (viewWidth == 0 || viewHeight == 0) return;
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0, 0, viewWidth, viewHeight);
        RectF bufferRect = new RectF(0, 0, previewSize.getHeight(), previewSize.getWidth());
        float centerX = viewRect.centerX();
        float centerY = viewRect.centerY();
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY());
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
            float scale = Math.max(
                    (float) viewHeight / previewSize.getHeight(),
                    (float) viewWidth / previewSize.getWidth());
            matrix.postScale(scale, scale, centerX, centerY);
            matrix.postRotate(rotation == Surface.ROTATION_90 ? -90f : 90f, centerX, centerY);
        } else if (rotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, centerX, centerY);
        }
        textureView.setTransform(matrix);
    }

    private int currentDisplayRotationDegrees() {
        int r = getWindowManager().getDefaultDisplay().getRotation();
        if (r == Surface.ROTATION_90) return 90;
        if (r == Surface.ROTATION_180) return 180;
        if (r == Surface.ROTATION_270) return 270;
        return 0;
    }

    private Size chooseSize(CameraCharacteristics ch) {
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        List<Size> yuvSizes = new ArrayList<>();
        List<Size> previewSizes = new ArrayList<>();
        if (map != null) {
            Size[] ys = map.getOutputSizes(ImageFormat.YUV_420_888);
            if (ys != null) yuvSizes.addAll(Arrays.asList(ys));
            Size[] ps = map.getOutputSizes(SurfaceTexture.class);
            if (ps != null) previewSizes.addAll(Arrays.asList(ps));
        }
        Size[] prefs = new Size[]{
                new Size(1280, 720), new Size(1920, 1080),
                new Size(960, 720), new Size(640, 480)
        };
        for (Size p : prefs) {
            if (containsSize(yuvSizes, p) && containsSize(previewSizes, p)) return p;
        }
        // 找 YUV 与预览都支持、宽高比接近 16:9 且不超过 1280 宽的最大尺寸
        Size best = null;
        for (Size s : yuvSizes) {
            if (!containsSize(previewSizes, s)) continue;
            if (s.getWidth() > 1280) continue;
            if (best == null || area(s) > area(best)) best = s;
        }
        if (best != null) return best;
        if (!yuvSizes.isEmpty()) return yuvSizes.get(yuvSizes.size() - 1);
        return new Size(PREFERRED_W, PREFERRED_H);
    }

    private static boolean containsSize(List<Size> list, Size target) {
        for (Size s : list) {
            if (s.getWidth() == target.getWidth() && s.getHeight() == target.getHeight()) return true;
        }
        return false;
    }

    private static long area(Size s) {
        return (long) s.getWidth() * s.getHeight();
    }

    private void createCaptureSession(final CameraDevice camera) {
        try {
            if (imageReader != null) imageReader.close();
            imageReader = ImageReader.newInstance(
                    previewSize.getWidth(), previewSize.getHeight(), ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader reader) {
                    onFrameAvailable(reader);
                }
            }, cameraHandler);

            List<Surface> outputs = Arrays.asList(previewSurface, imageReader.getSurface());
            camera.createCaptureSession(outputs, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    if (!running || cameraDevice == null) {
                        session.close();
                        return;
                    }
                    captureSession = session;
                    startRepeating(camera, session);
                }
                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    modelError = "相机预览会话配置失败";
                    Log.e(TAG, "capture session configure failed");
                    postUiStatus();
                }
            }, cameraHandler);
        } catch (Throwable t) {
            modelError = "创建预览会话失败: " + t.getMessage();
            Log.e(TAG, "createCaptureSession failed", t);
        }
    }

    private void startRepeating(CameraDevice camera, CameraCaptureSession session) {
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewSurface);
            if (imageReader != null) b.addTarget(imageReader.getSurface());
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            session.setRepeatingRequest(b.build(), null, cameraHandler);
            Log.i(TAG, "Repeating request started " + previewSize);
            postUiStatus();
        } catch (Throwable t) {
            modelError = "启动预览失败: " + t.getMessage();
            Log.e(TAG, "startRepeating failed", t);
            postUiStatus();
        }
    }

    private static class Detection {
        List<NormalizedLandmark> lm;
        List<Landmark> world;
        String label = "";
        float score = 0f;
        int rx, ry, rw, rh;
        String source = "";
    }

    private void onFrameAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            if (!running) return;
            if (!modelReady || handLandmarker == null) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastInferMs < INFER_MIN_INTERVAL_MS) return;
            lastInferMs = now;

            long t0 = SystemClock.uptimeMillis();
            Bitmap bmp = yuvToBitmap(image, previewSize.getWidth(), previewSize.getHeight());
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
                    handPos = String.format(java.util.Locale.US,
                            " pos=(%.2f,%.2f) size=(%.2f,%.2f)",
                            (minX + maxX) / 2f / imgW, (minY + maxY) / 2f / imgH,
                            (maxX - minX) / imgW, (maxY - minY) / imgH);
                }
            }
            updateGestureState(okFrame, now);
            updateFps(now);
            debugLog(now, ratio2d, ratio3d, okFrame, handPos, det != null ? det.source : "-");
            maybePostUi(okFrame, ratio2d);
        } catch (Throwable t) {
            Log.e(TAG, "frame processing failed", t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * 全画幅 + 多尺度扫描 + 检出后跟踪：
     * 1) 有跟踪框时，只对跟踪框外扩区域做高分辨率识别（相当于人眼注视，仍跟随手的位置）；
     * 2) 无跟踪框时，先看完整画面（全摄像头）；
     * 3) 全幅没检出时，把整幅画面按 2×2 重叠分块扫描，覆盖全画面，让远处小手在输入里相对变大；
     * 4) 跟丢后自动回到全画幅扫描，绝不固定只盯屏幕中间。
     */
    private Detection detectForFrame(long now, int imgW, int imgH) {
        Detection det = null;
        if (trackBox != null && now - lastTrackSeenMs <= 700L) {
            int[] c = computeTrackCrop(trackBox, imgW, imgH);
            det = detectRegion(c[0], c[1], c[2], c[3]);
            if (det != null) {
                det.source = "track";
                updateTrack(det, now, imgW, imgH);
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
            updateTrack(det, now, imgW, imgH);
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
                        updateTrack(det, now, imgW, imgH);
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
                            + String.format(java.util.Locale.US, "%.2f", c.score()) + ")";
                    d.score = c.score();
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
        float bw = box.width();
        float bh = box.height();
        float cw = Math.max(bw * 2.4f, 260f);
        float ch = Math.max(bh * 2.0f, 360f);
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

    private void updateTrack(Detection det, long now, int imgW, int imgH) {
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
            okDetail = handPresent ? "未命中" : "未检测到手";
            return;
        }
        if (okSinceMs < 0) okSinceMs = now;
        long held = now - okSinceMs;
        okDetail = "命中 · 保持 " + held + "ms";
        if (armed && held >= OK_HOLD_MS && now - lastTriggerMs >= TRIGGER_COOLDOWN_MS) {
            armed = false;
            lastTriggerMs = now;
            triggerCount++;
            lastTriggerText = formatTime(System.currentTimeMillis());
            Log.i(TAG, "=== OK TRIGGER #" + triggerCount + " ===");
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
            Log.w(TAG, "AudioManager dispatch failed, fallback to su input keyevent: " + t);
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{
                            "su", "0", "-c", "input keyevent 85"});
                    int code = p.waitFor();
                    Log.i(TAG, "su input keyevent 85 exited " + code);
                } catch (Throwable t) {
                    Log.e(TAG, "su input keyevent failed", t);
                }
            }
        }, "pilot-gesture-key").start();
    }

    private float tipDistanceRatio(List<NormalizedLandmark> lm, int w, int h) {
        float palm = Math.max(1f, Math.max(dist(lm, 0, 9, w, h), dist(lm, 0, 5, w, h)));
        return dist(lm, 4, 8, w, h) / palm;
    }

    /**
     * OK 判定：拇指尖(4)与食指尖(8)靠近成环，其余三指（中/无名/小指）伸直。
     * 所有距离都按当前帧像素尺寸计算，并用掌长归一化，距离/朝向变化时更稳。
     */
    private boolean evaluateOk(List<NormalizedLandmark> lm, int w, int h) {
        float palm = Math.max(1f, Math.max(dist(lm, 0, 9, w, h), dist(lm, 0, 5, w, h)));
        float tipGap = dist(lm, 4, 8, w, h);
        if (tipGap > palm * 0.55f) return false;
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

    /** 用 MediaPipe 的 3D world landmarks 做 OK 判定，减少距离/斜视角下的 2D 投影误差。 */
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

    private void postUiStatus() {
        runOnUiThread(new Runnable() {
            @Override public void run() { refreshStatsUi(); }
        });
    }

    private void maybePostUi(final boolean okFrame, final float ratio) {
        long now = SystemClock.uptimeMillis();
        if (now - lastUiUpdateMs < 120) return;
        lastUiUpdateMs = now;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                overlay.setHandState(handPresent, okNow);
                if (modelError != null) {
                    statsView.setText("错误：" + modelError);
                    return;
                }
                refreshStatsUi();
            }
        });
    }

    private void refreshStatsUi() {
        StringBuilder sb = new StringBuilder();
        if (modelError != null) {
            sb.append("错误：").append(modelError);
        } else {
            sb.append("模型: ").append(modelReady ? "就绪" : "加载中…");
            if (previewSize != null) sb.append(" · 相机 ").append(previewSize.getWidth())
                    .append('×').append(previewSize.getHeight());
            sb.append(" · ").append(String.format(java.util.Locale.US, "%.1f", fps)).append(" fps");
            sb.append(" · 耗时 ").append(lastInferCostMs).append("ms");
            sb.append(" · 模式 ").append(visionMode).append("\n");
            sb.append("手: ").append(handPresent ? ("检测到 1 只 " + handLabel) : "未检测到");
            sb.append(" · OK: ").append(okDetail.isEmpty() ? "—" : okDetail);
        }
        statsView.setText(sb.toString());
        triggerView.setText("触发次数 " + triggerCount + " · 最近 " + lastTriggerText);
    }

    private void debugLog(long now, float ratio2d, float ratio3d, boolean okFrame,
                          String handPos, String source) {
        if (now - lastDebugLogMs < 500) return;
        lastDebugLogMs = now;
        if (!handPresent) {
            Log.i(TAG, "frame: no hand, mode=" + visionMode
                    + ", fps=" + String.format(java.util.Locale.US, "%.1f", fps)
                    + ", cost=" + lastInferCostMs + "ms");
        } else {
            Log.i(TAG, "frame: hand=1 " + handLabel + " ok=" + okFrame
                    + " tip2d=" + String.format(java.util.Locale.US, "%.2f", ratio2d)
                    + " tip3d=" + String.format(java.util.Locale.US, "%.2f", ratio3d)
                    + handPos
                    + " src=" + source + " mode=" + visionMode
                    + " fps=" + String.format(java.util.Locale.US, "%.1f", fps)
                    + " cost=" + lastInferCostMs + "ms");
        }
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

        // 直接把 YUV 转置写成竖正图（顺时针 270° / 逆时针 90°），零额外旋转开销。
        // 输出：宽=rawH，高=rawW；raw(x,y) -> upright(y, rawW-1-x)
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
                        closeCameraInternal();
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
                closeCameraInternal();
            }
        } else {
            closeCameraInternal();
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
        visionMode = "全幅";
        handPresent = false;
        okNow = false;
        okSinceMs = -1L;
        armed = true;
        overlay.setHandState(false, false);
        fps = 0;
        fpsFrameCount = 0;
        fpsWindowStart = 0;
    }

    private void closeCameraInternal() {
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
        if (previewSurface != null) {
            try { previewSurface.release(); } catch (Throwable ignored) { }
            previewSurface = null;
        }
    }

    /** 在预览上绘制无遮挡的状态提示：不再画固定引导框，手可以在画面任意位置。 */
    private static class GestureOverlay extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pill = new RectF();
        private volatile boolean hand;
        private volatile boolean ok;

        GestureOverlay(Context context) {
            super(context);
            bgPaint.setStyle(Paint.Style.FILL);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(true);
        }

        void setHandState(boolean hand, boolean ok) {
            if (this.hand != hand || this.ok != ok) {
                this.hand = hand;
                this.ok = ok;
                postInvalidate();
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            float density = getResources().getDisplayMetrics().density;
            float cx = w / 2f;
            float cy = h * 0.42f;
            if (ok) {
                textPaint.setTextSize(44f * density);
                bgPaint.setColor(Color.argb(120, 43, 107, 255));
                pill.set(cx - 110f * density, cy - 62f * density, cx + 110f * density, cy + 20f * density);
                canvas.drawRoundRect(pill, 36f * density, 36f * density, bgPaint);
                canvas.drawText("OK", cx, cy, textPaint);
            } else {
                String hint = hand ? "检测到手，比出 OK" : "手可在画面任意位置，比出 OK";
                textPaint.setTextSize(22f * density);
                float tw = textPaint.measureText(hint);
                float top = h * 0.10f;
                pill.set(cx - tw / 2 - 28f * density, top, cx + tw / 2 + 28f * density, top + 52f * density);
                bgPaint.setColor(Color.argb(110, 15, 23, 42));
                canvas.drawRoundRect(pill, 26f * density, 26f * density, bgPaint);
                textPaint.setColor(hand ? Color.parseColor("#A7F3D0") : Color.WHITE);
                canvas.drawText(hint, cx, top + 34f * density, textPaint);
                textPaint.setColor(Color.WHITE);
            }
        }
    }
}
