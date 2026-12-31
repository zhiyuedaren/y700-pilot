package com.y700.pilot;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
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
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 推动式光标实验页：
 * - 第一次伸出食指（其余三指弯曲）时，光标出现在屏幕中央；之后每次出现在上一次停留的位置；
 * - 每次伸稳食指 = 一次推动：掌心相对当前锚点的位移按手掌尺寸归一化后推动光标，
 *   单次推动有死区和步长上限，推完收指光标留在原地，可反复“推一下挪一步”；
 * - 手收起来或移出画面约 0.18s/0.65s 后光标隐藏但位置和吸附状态保留。
 */
public class GestureCursorActivity extends Activity {
    private static final String TAG = "PilotCursor";
    private static final String MODEL_ASSET = "hand_landmarker.task";
    private static final int REQ_CAMERA = 7002;
    private static final int PREFERRED_W = 1280;
    private static final int PREFERRED_H = 720;
    private static final long INFER_MIN_INTERVAL_MS = 45L;
    private static final float JOY_DEADZONE_PALM = 0.08f;
    private static final float JOY_MAX_OFFSET_PALM = 0.36f;
    private static final float JOY_MAX_SPEED_PX_S = 2200f;
    private static final float JOY_VELOCITY_TAU_S = 0.07f;
    private static final float JOY_STOP_TAU_S = 0.035f;
    private static final float SNAP_RELEASE_PALM = 0.20f;
    private static final long POINT_DEBOUNCE_MS = 60L;
    private static final long POINT_RELEASE_GRACE_MS = 650L;
    private static final int MAX_TRACK_MISSES = 8;
    private static final float[] TARGET_NORM_X = {0.20f, 0.80f, 0.20f, 0.80f};
    private static final float[] TARGET_NORM_Y = {0.28f, 0.28f, 0.72f, 0.72f};
    private static final float SNAP_ENTER_DP = 62f;
    private static final float SNAP_RELEASE_FACTOR = 1.8f;

    private CursorView cursorView;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private volatile boolean running;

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
    private volatile float fps;
    private long lastInferCostMs;

    private volatile boolean handPresent = false;
    private volatile boolean pointing = false;
    private volatile boolean cursorActive = false;
    private volatile boolean cursorEverShown = false;
    private volatile float cursorNormX = 0.5f;
    private volatile float cursorNormY = 0.5f;
    private volatile String handLabel = "";
    private volatile String visionMode = "全幅";
    private volatile String errorText = "";
    private volatile Bitmap debugPreview;

    private boolean pointingRaw = false;
    private boolean strokeActive = false;      // 一次“推动”过程：伸食指开始，收食指结束，结束后重新定锚点
    private long pointingStartMs = -1L;
    private long lastPointingSeenMs = 0L;
    private float anchorX, anchorY;          // 本次摇杆的中心（掌心画面位置）
    private float joystickZeroPalm = JOY_DEADZONE_PALM; // 当前推动死区（手掌单位）
    private float velPxX = 0f, velPxY = 0f;  // 摇杆输出的光标速度（屏幕 px/s）
    private long lastMoveMs = 0L;
    private float baseCursorNormX = 0.5f;     // 本次激活时屏幕上的起点（首次为中央，之后为上次停留位置）
    private float baseCursorNormY = 0.5f;
    private volatile int snappedTarget = -1;   // -1 未吸附，0..3 吸附在 A..D
    private float snapAnchorX, snapAnchorY;    // 吸附瞬间的掌心画面位置
    private int blockedSnapTarget = -1;        // 刚脱离的目标，光标离开吸附半径前不再重复吸它

    private boolean filterInit = false;
    private float filterX, filterY;      // 掌心位置（送入模型的竖幅帧像素，平滑后）
    private float palmScale = 80f;        // 手掌尺度（帧像素），用于抵消远近/角度造成的透视缩放
    private boolean palmScaleInit = false;
    private float prevRawX, prevRawY;
    private long lastFilterMs;
    private long lastDebugLogMs;
    private long lastIdleLogMs;
    private long lastUiPostMs;
    private volatile float debugPalmPx = 0f;
    private volatile float debugCenterX = 0f;
    private volatile float debugCenterY = 0f;
    private volatile boolean joyVisible = false;
    private volatile float joyNormX = 0f, joyNormY = 0f; // 相对最大偏移的归一化量（屏幕方向盘）
    private volatile float joyMagPalm = 0f;
    private volatile float joyDisplayZeroPalm = JOY_DEADZONE_PALM;
    private volatile float joySpeedPxS = 0f;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cursorView = new CursorView(this);
        setContentView(cursorView);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startSession();
        } else {
            errorText = "需要相机权限";
            cursorView.invalidate();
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
        super.onPause();
        stopSession();
    }

    private void startSession() {
        if (running) return;
        running = true;
        modelReady = false;
        modelError = null;
        errorText = "";
        pointing = false;
        pointingRaw = false;
        strokeActive = false;
        cursorActive = false;
        cursorEverShown = false;
        cursorNormX = 0.5f;
        cursorNormY = 0.5f;
        snappedTarget = -1;
        blockedSnapTarget = -1;
        joyVisible = false;
        joyNormX = 0f;
        joyNormY = 0f;
        joyMagPalm = 0f;
        joyDisplayZeroPalm = JOY_DEADZONE_PALM;
        joySpeedPxS = 0f;
        handPresent = false;
        filterInit = false;
        palmScaleInit = false;
        cameraThread = new HandlerThread("pilot-cursor-camera");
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
            float tipX = 0f, tipY = 0f;
            float palmCx = 0f, palmCy = 0f, palmPx = 0f;
            String handPos = "";
            if (det != null) {
                handLabel = det.label;
                List<NormalizedLandmark> lm = det.lm;
                if (lm != null && lm.size() >= 21) {
                    boolean p2d = evaluatePointing2d(lm, det.rw, det.rh);
                    boolean p3d = det.world != null && det.world.size() >= 21
                            && evaluatePointingWorld(det.world);
                    isPointing = p2d || p3d;
                    NormalizedLandmark tip = lm.get(8);
                    tipX = det.rx + tip.x() * det.rw;
                    tipY = det.ry + tip.y() * det.rh;
                    // 用掌心（手腕+四个掌指关节平均）作为移动量，避免食指指向镜头时透视缩短；
                    // 用手掌像素尺寸归一化，远近响应一致。
                    float sumX = 0f, sumY = 0f;
                    int[] palmIdx = new int[]{0, 5, 9, 13, 17};
                    for (int idx : palmIdx) {
                        NormalizedLandmark p = lm.get(idx);
                        sumX += det.rx + p.x() * det.rw;
                        sumY += det.ry + p.y() * det.rh;
                    }
                    palmCx = sumX / palmIdx.length;
                    palmCy = sumY / palmIdx.length;
                    NormalizedLandmark w0 = lm.get(0);
                    NormalizedLandmark m0 = lm.get(9);
                    NormalizedLandmark i5 = lm.get(5);
                    NormalizedLandmark p17 = lm.get(17);
                    float wx = det.rx + w0.x() * det.rw, wy = det.ry + w0.y() * det.rh;
                    float mx = det.rx + m0.x() * det.rw, my = det.ry + m0.y() * det.rh;
                    float ix = det.rx + i5.x() * det.rw, iy = det.ry + i5.y() * det.rh;
                    float px17 = det.rx + p17.x() * det.rw, py17 = det.ry + p17.y() * det.rh;
                    float dLen = (float) Math.hypot(mx - wx, my - wy);
                    float dWid = (float) Math.hypot(px17 - ix, py17 - iy);
                    palmPx = Math.max(12f, Math.max(dLen, dWid));
                    handPos = String.format(Locale.US, " tip=(%.0f,%.0f) palm=(%.0f,%.0f) palmPx=%.0f",
                            tipX, tipY, palmCx, palmCy, palmPx);
                }
            }
            debugPalmPx = palmPx;
            debugCenterX = palmCx;
            debugCenterY = palmCy;
            updateCursor(isPointing, palmCx, palmCy, palmPx, det != null, now);
            pointing = isPointing;
            updateFps(now);
            debugLog(now, isPointing, det, handPos);
            maybePostUi();
        } catch (Throwable t) {
            Log.e(TAG, "frame processing failed", t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 相对映射：掌心激活时记录锚点，光标先回屏幕中心，再按掌心位移/手掌尺寸相对移动。 */
    private void updateCursor(boolean isPointing, float cxRaw, float cyRaw, float palmPxRaw,
                              boolean handVisible, long now) {
        if (isPointing) {
            if (palmPxRaw > 1f) {
                if (!palmScaleInit) {
                    palmScale = palmPxRaw;
                    palmScaleInit = true;
                } else {
                    palmScale += 0.25f * (palmPxRaw - palmScale);
                }
            }
            float sx, sy;
            if (!filterInit || now - lastFilterMs > 300) {
                filterX = sx = cxRaw;
                filterY = sy = cyRaw;
                prevRawX = cxRaw;
                prevRawY = cyRaw;
                filterInit = true;
            } else {
                long dtMs = Math.max(1L, now - lastFilterMs);
                float dt = dtMs / 1000f;
                float rawDx = cxRaw - prevRawX;
                float rawDy = cyRaw - prevRawY;
                // 速度也按手掌尺寸归一化，远近的平滑强度保持一致
                float speedPalm = (float) Math.hypot(rawDx, rawDy)
                        / Math.max(1f, palmScale) / dt;
                float alpha = 0.25f + 0.65f * Math.min(1f, speedPalm / 3.5f);
                filterX += alpha * (cxRaw - filterX);
                filterY += alpha * (cyRaw - filterY);
                prevRawX = cxRaw;
                prevRawY = cyRaw;
                sx = filterX;
                sy = filterY;
            }
            lastFilterMs = now;

            if (!pointingRaw) {
                pointingStartMs = now;
                strokeActive = false;
            }
            pointingRaw = true;
            lastPointingSeenMs = now;

            int vw = cursorView.getViewWidth();
            int vh = cursorView.getViewHeight();

            // 每次重新伸稳食指 = 归零虚拟摇杆：以当前手的位置为中心，光标从当前位置继续控制
            if (!strokeActive && now - pointingStartMs >= POINT_DEBOUNCE_MS) {
                strokeActive = true;
                anchorX = sx;
                anchorY = sy;
                velPxX = 0f;
                velPxY = 0f;
                lastMoveMs = now;
                joystickZeroPalm = JOY_DEADZONE_PALM;
                boolean wasCursorActive = cursorActive;
                if (snappedTarget >= 0) {
                    snapAnchorX = sx;
                    snapAnchorY = sy;
                    cursorNormX = TARGET_NORM_X[snappedTarget];
                    cursorNormY = TARGET_NORM_Y[snappedTarget];
                } else if (!cursorEverShown) {
                    cursorNormX = 0.5f;
                    cursorNormY = 0.5f;
                    cursorEverShown = true;
                }
                baseCursorNormX = cursorNormX;
                baseCursorNormY = cursorNormY;
                cursorActive = true;
                if (!wasCursorActive) {
                    Log.i(TAG, "CURSOR SHOW at=("
                            + String.format(Locale.US, "%.3f,%.3f", cursorNormX, cursorNormY)
                            + ") anchor=("
                            + String.format(Locale.US, "%.1f,%.1f", sx, sy)
                            + ") snap=" + snappedTarget
                            + " palmPx=" + String.format(Locale.US, "%.1f", palmScale));
                } else {
                    Log.i(TAG, "JOY START at=("
                            + String.format(Locale.US, "%.3f,%.3f", cursorNormX, cursorNormY)
                            + ") snap=" + snappedTarget);
                }
            }

            if (strokeActive && vw > 0 && vh > 0) {
                float scale = Math.max(8f, palmScale);
                float density = getResources().getDisplayMetrics().density;
                float enterPx = SNAP_ENTER_DP * density;
                long dtMs = Math.max(1L, Math.min(90L, now - lastMoveMs));
                lastMoveMs = now;
                float dt = dtMs / 1000f;

                if (snappedTarget >= 0) {
                    int ti = snappedTarget;
                    // 吸附期间光标钉在目标中心；摇杆偏移超过释放阈值才离开
                    cursorNormX = TARGET_NORM_X[ti];
                    cursorNormY = TARGET_NORM_Y[ti];
                    baseCursorNormX = cursorNormX;
                    baseCursorNormY = cursorNormY;
                    velPxX = 0f;
                    velPxY = 0f;
                    float movePalm = (float) Math.hypot(sx - snapAnchorX, sy - snapAnchorY) / scale;
                    if (movePalm > SNAP_RELEASE_PALM) {
                        blockedSnapTarget = ti;
                        snappedTarget = -1;
                        joystickZeroPalm = SNAP_RELEASE_PALM;
                        Log.i(TAG, "SNAP RELEASE target=" + ti
                                + " movePalm=" + String.format(Locale.US, "%.2f", movePalm));
                    }
                }

                if (snappedTarget < 0) {
                    // 虚拟摇杆：以本次归零时的手为中心，掌心朝某方向偏移产生该方向速度，
                    // 偏得越多速度越快；回到中心死区内速度归零。帧是侧置竖幅：
                    // 帧 y 偏移 = 屏幕横向，帧 x 偏移 = 屏幕竖向。
                    float dxFrame = sx - anchorX;
                    float dyFrame = sy - anchorY;
                    float rawLen = (float) Math.hypot(dxFrame, dyFrame);
                    float mag = rawLen / scale;
                    float targetVx = 0f, targetVy = 0f;
                    if (mag > joystickZeroPalm && rawLen > 1e-4f) {
                        float usable = Math.max(0.02f, JOY_MAX_OFFSET_PALM - joystickZeroPalm);
                        float norm = Math.min(1f, (mag - joystickZeroPalm) / usable);
                        float speed = JOY_MAX_SPEED_PX_S * norm;
                        targetVx = (dyFrame / rawLen) * speed;
                        targetVy = (dxFrame / rawLen) * speed;
                    }
                    float curSp = (float) Math.hypot(velPxX, velPxY);
                    float tgtSp = (float) Math.hypot(targetVx, targetVy);
                    float tau = tgtSp < curSp ? JOY_STOP_TAU_S : JOY_VELOCITY_TAU_S;
                    float a = 1f - (float) Math.exp(-dt / tau);
                    velPxX += a * (targetVx - velPxX);
                    velPxY += a * (targetVy - velPxY);

                    float px = cursorNormX * vw + velPxX * dt;
                    float py = cursorNormY * vh + velPxY * dt;
                    applyCursorPx(px, py, vw, vh, density);

                    if (blockedSnapTarget >= 0) {
                        float bx = TARGET_NORM_X[blockedSnapTarget] * vw;
                        float by = TARGET_NORM_Y[blockedSnapTarget] * vh;
                        float cx = cursorNormX * vw;
                        float cy = cursorNormY * vh;
                        if (Math.hypot(cx - bx, cy - by) > enterPx * 1.05f) {
                            blockedSnapTarget = -1;
                        }
                    }
                    // 磁吸进入：光标经过目标进入半径时吸到中心并重新归零摇杆
                    float cx = cursorNormX * vw;
                    float cy = cursorNormY * vh;
                    int best = -1;
                    float bestDist = Float.MAX_VALUE;
                    for (int i = 0; i < TARGET_NORM_X.length; i++) {
                        if (i == blockedSnapTarget) continue;
                        float tx = TARGET_NORM_X[i] * vw;
                        float ty = TARGET_NORM_Y[i] * vh;
                        float d = (float) Math.hypot(cx - tx, cy - ty);
                        if (d <= enterPx && d < bestDist) {
                            bestDist = d;
                            best = i;
                        }
                    }
                    if (best >= 0) {
                        snappedTarget = best;
                        snapAnchorX = sx;
                        snapAnchorY = sy;
                        anchorX = sx;
                        anchorY = sy;
                        velPxX = 0f;
                        velPxY = 0f;
                        joystickZeroPalm = JOY_DEADZONE_PALM;
                        cursorNormX = TARGET_NORM_X[best];
                        cursorNormY = TARGET_NORM_Y[best];
                        baseCursorNormX = cursorNormX;
                        baseCursorNormY = cursorNormY;
                        Log.i(TAG, "SNAP LOCK target=" + best
                                + " dist=" + String.format(Locale.US, "%.0f", bestDist));
                    }
                }

                // 更新右下角虚拟摇杆 HUD：锚点、死区、实时偏移与速度
                if (snappedTarget >= 0) {
                    updateJoyHud(sx - snapAnchorX, sy - snapAnchorY, scale,
                            SNAP_RELEASE_PALM, (float) Math.hypot(velPxX, velPxY));
                } else {
                    updateJoyHud(sx - anchorX, sy - anchorY, scale,
                            joystickZeroPalm, (float) Math.hypot(velPxX, velPxY));
                }
            }
        } else {
            pointingRaw = false;
            strokeActive = false;
            pointingStartMs = -1L;
            velPxX = 0f;
            velPxY = 0f;
            joyVisible = false;
            joyNormX = 0f;
            joyNormY = 0f;
            joyMagPalm = 0f;
            joySpeedPxS = 0f;
            // 收食指后光标保留当前位置；短暂漏检时多留一会，避免光标闪烁
            long grace = handVisible ? 180L : POINT_RELEASE_GRACE_MS;
            if (cursorActive && now - lastPointingSeenMs > grace) {
                cursorActive = false;
                Log.i(TAG, "CURSOR HIDE");
            }
        }
    }

    private void updateJoyHud(float dxFrame, float dyFrame, float scale,
                              float zeroPalm, float speedPxS) {
        float screenPalmX = dyFrame / scale; // 帧 y → 屏幕横向
        float screenPalmY = dxFrame / scale; // 帧 x → 屏幕竖向
        joyNormX = screenPalmX / JOY_MAX_OFFSET_PALM;
        joyNormY = screenPalmY / JOY_MAX_OFFSET_PALM;
        joyMagPalm = (float) Math.hypot(dxFrame, dyFrame) / scale;
        joyDisplayZeroPalm = zeroPalm;
        joySpeedPxS = speedPxS;
        joyVisible = true;
    }

    private void applyCursorPx(float px, float py, int vw, int vh, float density) {
        float margin = 26f * density;
        px = Math.max(margin, Math.min(vw - margin, px));
        py = Math.max(margin, Math.min(vh - margin, py));
        cursorNormX = px / vw;
        cursorNormY = py / vh;
    }

    /** 指向手势：食指明显最长，中指/无名指/小指弯曲。 */
    private boolean evaluatePointing2d(List<NormalizedLandmark> lm, int w, int h) {
        float palm = Math.max(1f, Math.max(dist(lm, 0, 9, w, h), dist(lm, 0, 5, w, h)));
        float dIndex = dist(lm, 0, 8, w, h);
        float dMid = dist(lm, 0, 12, w, h);
        float dRing = dist(lm, 0, 16, w, h);
        float dPinky = dist(lm, 0, 20, w, h);
        if (dIndex < palm * 0.75f) return false;
        // 食指必须真的伸直：指尖比 PIP/MCP 更远离手腕，且 PIP→TIP 指节有足够长度（排除握拳）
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

    private Detection detectForFrame(long now, int imgW, int imgH) {
        Detection det = null;
        // 跟踪框粘性：短暂漏检时逐步扩大局部搜索并保留更久，避免退回全幅后找不到远处的小手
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
            @Override public void run() { cursorView.invalidate(); }
        });
    }

    private void debugLog(long now, boolean isPointing, Detection det, String handPos) {
        if (!handPresent || det == null) {
            // 空场降频，避免刷掉有效日志
            if (now - lastIdleLogMs < 2000) return;
            lastIdleLogMs = now;
            lastDebugLogMs = now;
            Log.i(TAG, "frame: no hand, mode=" + visionMode
                    + ", fps=" + String.format(Locale.US, "%.1f", fps)
                    + ", cost=" + lastInferCostMs + "ms");
            return;
        }
        if (now - lastDebugLogMs < 500) return;
        lastDebugLogMs = now;
        {
            String ratios = "";
            List<NormalizedLandmark> lm = det.lm;
            if (lm != null && lm.size() >= 21) {
                int w = det.rw, h = det.rh;
                float palm = Math.max(1f, Math.max(dist(lm, 0, 9, w, h), dist(lm, 0, 5, w, h)));
                float idx = dist(lm, 0, 8, w, h) / palm;
                float idxPip = dist(lm, 0, 8, w, h) / Math.max(1f, dist(lm, 0, 6, w, h));
                float mid = dist(lm, 0, 12, w, h) / Math.max(1f, dist(lm, 0, 10, w, h));
                float ring = dist(lm, 0, 16, w, h) / Math.max(1f, dist(lm, 0, 14, w, h));
                float pinky = dist(lm, 0, 20, w, h) / Math.max(1f, dist(lm, 0, 18, w, h));
                ratios = String.format(Locale.US,
                        " idxPalm=%.2f idxPip=%.2f mid=%.2f ring=%.2f pinky=%.2f",
                        idx, idxPip, mid, ring, pinky);
            }
            Log.i(TAG, "frame: hand=1 " + handLabel + " point=" + isPointing
                    + " cursor=" + (cursorActive ? String.format(Locale.US,
                    "ON(%.2f,%.2f)", cursorNormX, cursorNormY) : "OFF")
                    + handPos + ratios + (snappedTarget >= 0 ? " snap=" + snappedTarget : "")
                    + String.format(Locale.US, " joy=%.2f/%.0f", joyMagPalm, joySpeedPxS)
                    + " src=" + det.source + " mode=" + visionMode
                    + " fps=" + String.format(Locale.US, "%.1f", fps)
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
        filterInit = false;
        palmScaleInit = false;
        pointingRaw = false;
        strokeActive = false;
        pointing = false;
        cursorActive = false;
        handPresent = false;
        fps = 0;
        fpsFrameCount = 0;
        fpsWindowStart = 0;
        runOnUiThread(new Runnable() {
            @Override public void run() { cursorView.invalidate(); }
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

    /** 全屏实验画布：背景、参考目标、状态文字与虚拟光标全部用 Canvas 自绘。 */
    private class CursorView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorCore = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF tmpRect = new RectF();
        private volatile int viewW, viewH;

        CursorView(Context context) {
            super(context);
            bgPaint.setColor(Color.parseColor("#0B1220"));
            gridPaint.setStyle(Paint.Style.STROKE);
            gridPaint.setStrokeWidth(2f * getResources().getDisplayMetrics().density);
            gridPaint.setColor(Color.argb(26, 148, 163, 184));
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(4f * getResources().getDisplayMetrics().density);
            ringPaint.setColor(Color.argb(115, 148, 163, 184));
            textPaint.setColor(Color.parseColor("#E2E8F0"));
            textPaint.setTextAlign(Paint.Align.LEFT);
            pillPaint.setStyle(Paint.Style.FILL);
            cursorGlow.setColor(Color.argb(70, 43, 107, 255));
            cursorGlow.setStyle(Paint.Style.FILL);
            cursorPaint.setColor(Color.parseColor("#2B6BFF"));
            cursorPaint.setStyle(Paint.Style.FILL);
            cursorCore.setColor(Color.WHITE);
            cursorCore.setStyle(Paint.Style.FILL);
        }

        int getViewWidth() { return viewW; }
        int getViewHeight() { return viewH; }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            viewW = w;
            viewH = h;
        }

        private void drawPill(Canvas canvas, float x, float y, String text, float sizeDp) {
            float d = getResources().getDisplayMetrics().density;
            textPaint.setTextSize(sizeDp * d);
            textPaint.setTextAlign(Paint.Align.LEFT);
            float tw = textPaint.measureText(text);
            float pad = 14f * d;
            float h = 42f * d;
            tmpRect.set(x, y, x + tw + pad * 2, y + h);
            pillPaint.setColor(Color.argb(150, 15, 23, 42));
            canvas.drawRoundRect(tmpRect, 18f * d, 18f * d, pillPaint);
            canvas.drawText(text, x + pad, y + h * 0.68f, textPaint);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            float d = getResources().getDisplayMetrics().density;
            canvas.drawRect(0, 0, w, h, bgPaint);

            // 淡淡网格，方便感知光标是否在移动
            int stepX = Math.max(1, w / 12);
            int stepY = Math.max(1, h / 8);
            for (int x = stepX; x < w; x += stepX) canvas.drawLine(x, 0, x, h, gridPaint);
            for (int y = stepY; y < h; y += stepY) canvas.drawLine(0, y, w, y, gridPaint);

            // 4 个参考目标：吸附时高亮成实心蓝圈
            float tr = 52f * d;
            int snap = snappedTarget;
            for (int i = 0; i < TARGET_NORM_X.length; i++) {
                float tx = TARGET_NORM_X[i] * w;
                float ty = TARGET_NORM_Y[i] * h;
                boolean locked = (i == snap);
                if (locked) {
                    ringPaint.setStyle(Paint.Style.FILL);
                    ringPaint.setColor(Color.argb(70, 43, 107, 255));
                    canvas.drawCircle(tx, ty, tr, ringPaint);
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setColor(Color.parseColor("#2B6BFF"));
                    ringPaint.setStrokeWidth(9f * d);
                    canvas.drawCircle(tx, ty, tr, ringPaint);
                    ringPaint.setColor(Color.parseColor("#93C5FD"));
                    ringPaint.setStrokeWidth(4f * d);
                    canvas.drawCircle(tx, ty, tr * 0.72f, ringPaint);
                } else {
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setColor(Color.argb(115, 148, 163, 184));
                    ringPaint.setStrokeWidth(4f * d);
                    canvas.drawCircle(tx, ty, tr, ringPaint);
                }
                textPaint.setTextAlign(Paint.Align.CENTER);
                textPaint.setTextSize(18f * d);
                textPaint.setColor(locked ? Color.WHITE : Color.parseColor("#64748B"));
                canvas.drawText(String.valueOf((char) ('A' + i)), tx, ty + 7f * d, textPaint);
                ringPaint.setColor(Color.argb(115, 148, 163, 184));
                ringPaint.setStrokeWidth(4f * d);
            }
            textPaint.setColor(Color.parseColor("#E2E8F0"));

            drawPill(canvas, 22f * d, 24f * d,
                    "虚拟摇杆光标 · 伸食指偏向某方向移动，回中停（右下角为摇杆）", 20f);
            int snapNow = snappedTarget;
            drawPill(canvas, 22f * d, h - 54f * d,
                    "手: " + (handPresent ? handLabel : "未检测到")
                            + (pointing ? " · 指向中" : " · 未指向")
                            + (snapNow >= 0 ? " · 吸附" + (char) ('A' + snapNow) : "")
                            + " · " + visionMode
                            + " · " + String.format(Locale.US, "%.1f", fps) + " fps",
                    16f);
            if (errorText != null && !errorText.isEmpty()) {
                drawPill(canvas, 22f * d, 80f * d, "错误: " + errorText, 16f);
            }

            // 调试：右上角显示送入模型的帧，按横屏重力方向摆正并镜像成自拍预览
            Bitmap prev = debugPreview;
            if (prev != null) {
                float pw = 176f * d;
                float ph = pw * 720f / 1280f;
                float px0 = w - pw - 24f * d;
                float py0 = 76f * d;
                tmpRect.set(px0, py0, px0 + pw, py0 + ph);
                pillPaint.setColor(Color.argb(230, 15, 23, 42));
                canvas.drawRoundRect(tmpRect, 12f * d, 12f * d, pillPaint);
                canvas.save();
                canvas.clipRect(tmpRect);
                // 源帧 720x1280 侧置：x_src -> 竖直向下，y_src -> 水平向右（镜像后自拍方向）
                Matrix m = new Matrix();
                m.setValues(new float[]{
                        0f, pw / prev.getHeight(), px0,
                        ph / prev.getWidth(), 0f, py0,
                        0f, 0f, 1f
                });
                canvas.drawBitmap(prev, m, null);
                canvas.restore();
            }

            // 右下角虚拟摇杆 HUD
            {
                float R = 74f * d;
                float jcx = w - 125f * d;
                float jcy = h - 125f * d;
                int snapId = snappedTarget;
                pillPaint.setColor(Color.argb(165, 15, 23, 42));
                canvas.drawCircle(jcx, jcy, R + 16f * d, pillPaint);

                // 死区 / 释放阈值圈
                float zeroRatio = Math.max(0f, Math.min(1f,
                        joyDisplayZeroPalm / JOY_MAX_OFFSET_PALM));
                ringPaint.setStyle(Paint.Style.FILL);
                ringPaint.setColor(Color.argb(55, 43, 107, 255));
                canvas.drawCircle(jcx, jcy, R * zeroRatio, ringPaint);
                ringPaint.setStyle(Paint.Style.STROKE);
                ringPaint.setColor(Color.argb(175, 147, 197, 253));
                ringPaint.setStrokeWidth(3f * d);
                canvas.drawCircle(jcx, jcy, R * zeroRatio, ringPaint);

                // 外圈与十字
                ringPaint.setStyle(Paint.Style.STROKE);
                ringPaint.setColor(Color.argb(135, 148, 163, 184));
                ringPaint.setStrokeWidth(4f * d);
                canvas.drawCircle(jcx, jcy, R, ringPaint);
                ringPaint.setStrokeWidth(2f * d);
                ringPaint.setColor(Color.argb(50, 148, 163, 184));
                canvas.drawLine(jcx - R, jcy, jcx + R, jcy, ringPaint);
                canvas.drawLine(jcx, jcy - R, jcx, jcy + R, ringPaint);

                // 摇杆头（按屏幕方向显示）
                float nx = joyNormX, ny = joyNormY;
                float nm = (float) Math.hypot(nx, ny);
                if (nm > 1f) {
                    nx /= nm;
                    ny /= nm;
                }
                float kx = jcx + nx * R;
                float ky = jcy + ny * R;
                if (joyVisible) {
                    canvas.drawCircle(kx, ky, 26f * d, cursorGlow);
                    canvas.drawCircle(kx, ky, 16f * d, cursorPaint);
                    canvas.drawCircle(kx, ky, 5f * d, cursorCore);
                } else {
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setColor(Color.argb(120, 148, 163, 184));
                    ringPaint.setStrokeWidth(3f * d);
                    canvas.drawCircle(jcx, jcy, 9f * d, ringPaint);
                }

                textPaint.setTextAlign(Paint.Align.CENTER);
                textPaint.setTextSize(14f * d);
                textPaint.setColor(Color.parseColor("#E2E8F0"));
                String hudText;
                if (snapId >= 0) {
                    hudText = String.format(Locale.US, "摇杆 · 已吸附 %c · 偏移 %.2f 掌",
                            (char) ('A' + snapId), joyMagPalm);
                } else if (joyVisible) {
                    hudText = String.format(Locale.US, "摇杆 · 偏移 %.2f 掌 · %.0f px/s",
                            joyMagPalm, joySpeedPxS);
                } else {
                    hudText = "摇杆 · 伸出食指后以手位为中心";
                }
                canvas.drawText(hudText, jcx, jcy - R - 16f * d, textPaint);
                textPaint.setTextAlign(Paint.Align.LEFT);
                ringPaint.setStyle(Paint.Style.STROKE);
                ringPaint.setColor(Color.argb(115, 148, 163, 184));
                ringPaint.setStrokeWidth(4f * d);
            }

            if (cursorActive) {
                float cx = cursorNormX * w;
                float cy = cursorNormY * h;
                canvas.drawCircle(cx, cy, 42f * d, cursorGlow);
                canvas.drawCircle(cx, cy, 26f * d, cursorPaint);
                canvas.drawCircle(cx, cy, 9f * d, cursorCore);
                ringPaint.setColor(Color.WHITE);
                ringPaint.setStrokeWidth(3f * d);
                canvas.drawCircle(cx, cy, 34f * d, ringPaint);
                ringPaint.setColor(Color.argb(115, 148, 163, 184));
                ringPaint.setStrokeWidth(4f * d);
            } else {
                // 光标未激活时在“上次停留位置”留一个很淡的指示环，提示下次会出现的位置
                float cx = cursorNormX * w;
                float cy = cursorNormY * h;
                ringPaint.setColor(Color.argb(45, 148, 163, 184));
                canvas.drawCircle(cx, cy, 26f * d, ringPaint);
                ringPaint.setColor(Color.argb(115, 148, 163, 184));
                ringPaint.setStrokeWidth(4f * d);
            }
        }
    }
}
