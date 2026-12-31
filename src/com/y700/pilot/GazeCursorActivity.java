package com.y700.pilot;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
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
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 视线光标实验页：
 * 1. 点击屏幕开始 9 点校准，按提示依次注视屏幕上的 9 个点；
 * 2. 用 MediaPipe FaceLandmarker 的 478 点（含虹膜）提取双眼虹膜偏移 + 鼻尖相对眼位（替代头姿）；
 * 3. 在校准点上拟合线性回归映射到屏幕坐标；
 * 4. 实时平滑输出光标，A~D 目标带吸附与 0.9s 停留确认（模拟“看哪里点哪里”）。
 */
public class GazeCursorActivity extends Activity {
    private static final String TAG = "PilotGaze";
    private static final String MODEL_ASSET = "face_landmarker.task";
    private static final int REQ_CAMERA = 7003;
    private static final int PREFERRED_W = 1280;
    private static final int PREFERRED_H = 720;
    private static final long INFER_MIN_INTERVAL_MS = 40L;
    private static final int FEATURES = 2;
    private static final int CAL_TOTAL = 9;
    private static final long CAL_SETTLE_MS = 900L;
    private static final long CAL_SAMPLE_MS = 1200L;
    private static final float[] CAL_X = {
            0.15f, 0.50f, 0.85f,
            0.15f, 0.50f, 0.85f,
            0.15f, 0.50f, 0.85f
    };
    private static final float[] CAL_Y = {
            0.20f, 0.20f, 0.20f,
            0.50f, 0.50f, 0.50f,
            0.80f, 0.80f, 0.80f
    };
    private static final float[] TARGET_NORM_X = {0.20f, 0.80f, 0.20f, 0.80f};
    private static final float[] TARGET_NORM_Y = {0.28f, 0.28f, 0.72f, 0.72f};
    private static final float SNAP_ENTER_DP = 105f;
    private static final float SNAP_RELEASE_FACTOR = 1.7f;
    private static final long DWELL_CLICK_MS = 900L;
    private static final long CLICK_FLASH_MS = 900L;

    private static final int PHASE_WAIT_START = 0;
    private static final int PHASE_CAL_SETTLE = 1;
    private static final int PHASE_CAL_SAMPLE = 2;
    private static final int PHASE_TRACK = 3;

    private GazeView gazeView;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private volatile boolean running;
    private float density = 2.3f;

    private String cameraId;
    private int camW = PREFERRED_W;
    private int camH = PREFERRED_H;
    private ImageReader imageReader;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;

    private FaceLandmarker faceLandmarker;
    private Bitmap frameBitmap;
    private int[] pixelBuffer;
    private volatile boolean modelReady;
    private String modelError;

    private long lastInferMs;
    private long fpsWindowStart;
    private int fpsFrameCount;
    private volatile float fps;
    private long lastInferCostMs;
    private long lastLogMs;
    private int lastLoggedLandmarks;

    private volatile int phase = PHASE_WAIT_START;
    private volatile int calibIndex = 0;
    private volatile float calibProgress = 0f;
    private long phaseStartMs;
    private int calibCount = 0;
    private final float[][] calibFeat = new float[CAL_TOTAL][FEATURES];
    private final float[] calibTargetX = new float[CAL_TOTAL];
    private final float[] calibTargetY = new float[CAL_TOTAL];
    private final List<float[]> sampleList = new ArrayList<>();
    private final float[] featSmooth = new float[FEATURES];
    private boolean featSmoothInit = false;
    private long lastFeatSeenMs = 0L;
    private long lastVideoTs = 0L;
    private final float[][] featHist = new float[5][FEATURES];
    private int featHistCount = 0;
    private int featHistPos = 0;
    private volatile float calibFitError = 0f;

    private boolean calibrated = false;
    private final double[] featMean = new double[FEATURES];
    private final double[] featStd = new double[FEATURES];
    private final double[] wX = new double[FEATURES + 1];
    private final double[] wY = new double[FEATURES + 1];
    private final float[] calibWX = new float[FEATURES + 1];
    private final float[] calibWY = new float[FEATURES + 1];

    private volatile boolean facePresent = false;
    private volatile boolean cursorActive = false;
    private volatile float gazeRawX = 0.5f, gazeRawY = 0.5f;
    private volatile float cursorNormX = 0.5f, cursorNormY = 0.5f;
    private float smoothX = 0.5f, smoothY = 0.5f;
    private float freeSmoothX = 0.5f, freeSmoothY = 0.5f;
    private boolean trackInit = false;
    private long lastFaceSeenMs = 0L;

    private volatile int snappedTarget = -1;
    private long dwellStartMs = 0L;
    private boolean dwellClicked = false;
    private volatile float dwellProgress = 0f;
    private volatile int lastClicked = -1;
    private volatile long clickFlashUntil = 0L;

    private volatile String errorText = "";
    private volatile Bitmap debugPreview;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        density = getResources().getDisplayMetrics().density;
        gazeView = new GazeView(this);
        setContentView(gazeView);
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
            gazeView.invalidate();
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
        phase = PHASE_WAIT_START;
        calibIndex = 0;
        calibProgress = 0f;
        calibCount = 0;
        calibrated = false;
        facePresent = false;
        cursorActive = false;
        snappedTarget = -1;
        dwellStartMs = 0L;
        dwellClicked = false;
        dwellProgress = 0f;
        lastClicked = -1;
        clickFlashUntil = 0L;
        trackInit = false;
        featSmoothInit = false;
        lastVideoTs = 0L;
        sampleList.clear();
        cameraThread = new HandlerThread("pilot-gaze-camera");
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
            FaceLandmarker.FaceLandmarkerOptions opts =
                    FaceLandmarker.FaceLandmarkerOptions.builder()
                            .setBaseOptions(base)
                            .setRunningMode(RunningMode.VIDEO)
                            .setNumFaces(1)
                            .setMinFaceDetectionConfidence(0.3f)
                            .setMinFacePresenceConfidence(0.4f)
                            .setMinTrackingConfidence(0.4f)
                            .setOutputFaceBlendshapes(false)
                            .setOutputFacialTransformationMatrixes(false)
                            .build();
            faceLandmarker = FaceLandmarker.createFromOptions(getApplicationContext(), opts);
            modelReady = true;
            Log.i(TAG, "Face model loaded in " + (SystemClock.uptimeMillis() - t0) + "ms");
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
                errorText = "未找到前置摄像头";
                return;
            }
            CameraCharacteristics ch = cm.getCameraCharacteristics(cameraId);
            Size size = chooseYuvSize(ch);
            camW = size.getWidth();
            camH = size.getHeight();
            Log.i(TAG, "Camera " + cameraId + " yuv=" + camW + "x" + camH);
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
            errorText = "相机打开失败: " + t.getMessage();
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
            imageReader = ImageReader.newInstance(camW, camH, ImageFormat.YUV_420_888, 2);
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
                        Log.i(TAG, "Repeating request started " + camW + "x" + camH);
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

    private void onFrameAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || !running || !modelReady || faceLandmarker == null) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastInferMs < INFER_MIN_INTERVAL_MS) return;
            lastInferMs = now;

            long t0 = SystemClock.uptimeMillis();
            Bitmap bmp = yuvToUprightBitmap(image, camW, camH);
            if (bmp == null) return;
            MPImage mp = new BitmapImageBuilder(bmp).build();
            long ts = now;
            if (ts <= lastVideoTs) ts = lastVideoTs + 1L;
            lastVideoTs = ts;
            FaceLandmarkerResult res = faceLandmarker.detectForVideo(mp, ts);
            List<NormalizedLandmark> lm = null;
            int nLandmarks = 0;
            if (res != null && res.faceLandmarks() != null && !res.faceLandmarks().isEmpty()) {
                List<NormalizedLandmark> first = res.faceLandmarks().get(0);
                if (first != null) {
                    nLandmarks = first.size();
                    if (first.size() >= 478) lm = first;
                }
            }
            float[] rawFeat = lm != null ? extractFeatures(lm, bmp.getWidth(), bmp.getHeight()) : null;
            float[] feat = smoothFeature(rawFeat, now);
            facePresent = feat != null;
            debugPreview = bmp;
            lastInferCostMs = SystemClock.uptimeMillis() - t0;

            processGaze(feat, now);
            updateFps(now);
            debugLog(now, nLandmarks, feat);
            maybePostUi();
        } catch (Throwable t) {
            Log.e(TAG, "frame processing failed", t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 从 478 点人脸特征中提取 5 维视线特征。 */
    private float[] extractFeatures(List<NormalizedLandmark> lm, int W, int H) {
        if (lm == null || lm.size() < 478) return null;
        // 双眼角点（MediaPipe 索引固定）：眼 A 33/133，眼 B 362/263
        float a33x = lm.get(33).x() * W, a33y = lm.get(33).y() * H;
        float a133x = lm.get(133).x() * W, a133y = lm.get(133).y() * H;
        float b263x = lm.get(263).x() * W, b263y = lm.get(263).y() * H;
        float b362x = lm.get(362).x() * W, b362y = lm.get(362).y() * H;
        float eAx = (a33x + a133x) * 0.5f, eAy = (a33y + a133y) * 0.5f;
        float eBx = (b263x + b362x) * 0.5f, eBy = (b263y + b362y) * 0.5f;
        float interdx = eBx - eAx, interdy = eBy - eAy;
        float inter = (float) Math.hypot(interdx, interdy);
        if (inter < 4f || !Float.isFinite(inter)) return null;
        float ux = interdx / inter, uy = interdy / inter;

        float midEx = (eAx + eBx) * 0.5f, midEy = (eAy + eBy) * 0.5f;
        float noseX = lm.get(1).x() * W, noseY = lm.get(1).y() * H;
        float nrelx = noseX - midEx, nrely = noseY - midEy;
        // v 轴垂直 u 轴，取指向鼻子/嘴的一侧，避免侧置画面下符号抖动
        float vx = -uy, vy = ux;
        if (vx * nrelx + vy * nrely < 0f) {
            vx = -vx;
            vy = -vy;
        }

        float wA = (float) Math.hypot(a33x - a133x, a33y - a133y);
        float wB = (float) Math.hypot(b263x - b362x, b263y - b362y);
        if (wA < 3f) wA = inter * 0.35f;
        if (wB < 3f) wB = inter * 0.35f;

        // 虹膜中心：468-472 与 473-477，按距离分配给左右眼
        float i1x = 0f, i1y = 0f, i2x = 0f, i2y = 0f;
        for (int i = 468; i <= 472; i++) {
            i1x += lm.get(i).x() * W;
            i1y += lm.get(i).y() * H;
        }
        i1x /= 5f; i1y /= 5f;
        for (int i = 473; i <= 477; i++) {
            i2x += lm.get(i).x() * W;
            i2y += lm.get(i).y() * H;
        }
        i2x /= 5f; i2y /= 5f;
        float d1A = (float) Math.hypot(i1x - eAx, i1y - eAy);
        float d1B = (float) Math.hypot(i1x - eBx, i1y - eBy);
        float iAx, iAy, iBx, iBy;
        if (d1A <= d1B) {
            iAx = i1x; iAy = i1y; iBx = i2x; iBy = i2y;
        } else {
            iAx = i2x; iAy = i2y; iBx = i1x; iBy = i1y;
        }

        float offAu = ((iAx - eAx) * ux + (iAy - eAy) * uy) / wA;
        float offAv = ((iAx - eAx) * vx + (iAy - eAy) * vy) / wA;
        float offBu = ((iBx - eBx) * ux + (iBy - eBy) * uy) / wB;
        float offBv = ((iBx - eBx) * vx + (iBy - eBy) * vy) / wB;

        float irisU = 0.5f * (offAu + offBu);
        float irisV = 0.5f * (offAv + offBv);
        float[] f = new float[]{irisU, irisV};
        for (float v : f) {
            if (!Float.isFinite(v) || Math.abs(v) > 5f) return null;
        }
        return f;
    }

    /** 特征 5 帧中值 + 限速指数平滑，过滤关键点瞬时跳变和眼镜反光抖动。 */
    private float[] smoothFeature(float[] raw, long now) {
        if (raw == null) return null;
        if (!featSmoothInit || now - lastFeatSeenMs > 900L) {
            featHistCount = 0;
            featHistPos = 0;
            for (int i = 0; i < FEATURES; i++) featHist[0][i] = raw[i];
            featHistCount = 1;
            featHistPos = 1;
            System.arraycopy(raw, 0, featSmooth, 0, FEATURES);
            featSmoothInit = true;
            lastFeatSeenMs = now;
            return featSmooth.clone();
        }
        for (int i = 0; i < FEATURES; i++) featHist[featHistPos][i] = raw[i];
        featHistPos = (featHistPos + 1) % featHist.length;
        if (featHistCount < featHist.length) featHistCount++;
        float[] med = new float[FEATURES];
        float[] vals = new float[featHistCount];
        for (int i = 0; i < FEATURES; i++) {
            for (int k = 0; k < featHistCount; k++) vals[k] = featHist[k][i];
            Arrays.sort(vals);
            med[i] = (featHistCount & 1) == 1 ? vals[featHistCount / 2]
                    : 0.5f * (vals[featHistCount / 2 - 1] + vals[featHistCount / 2]);
        }
        for (int i = 0; i < FEATURES; i++) {
            float delta = med[i] - featSmooth[i];
            if (delta > 0.03f) delta = 0.03f;
            if (delta < -0.03f) delta = -0.03f;
            featSmooth[i] += delta * 0.35f;
        }
        lastFeatSeenMs = now;
        return featSmooth.clone();
    }

    private static float median(List<float[]> samples, int idx) {
        int n = samples.size();
        float[] vals = new float[n];
        for (int i = 0; i < n; i++) vals[i] = samples.get(i)[idx];
        Arrays.sort(vals);
        if ((n & 1) == 1) return vals[n / 2];
        return 0.5f * (vals[n / 2 - 1] + vals[n / 2]);
    }

    private void processGaze(float[] feat, long now) {
        int ph = phase;
        if (ph == PHASE_CAL_SETTLE) {
            float t = Math.min(1f, Math.max(0f, (now - phaseStartMs) / (float) CAL_SETTLE_MS));
            calibProgress = 0.35f * t;
            if (now - phaseStartMs >= CAL_SETTLE_MS) {
                phase = PHASE_CAL_SAMPLE;
                phaseStartMs = now;
                sampleList.clear();
                calibProgress = 0.35f;
            }
            return;
        }
        if (ph == PHASE_CAL_SAMPLE) {
            if (feat != null) {
                sampleList.add(feat.clone());
            }
            long elapsed = now - phaseStartMs;
            float t = Math.min(1f, Math.max(0f, elapsed / (float) CAL_SAMPLE_MS));
            calibProgress = 0.35f + 0.65f * t;
            if (elapsed >= CAL_SAMPLE_MS) {
                if (sampleList.size() >= 5) {
                    float[] avg = new float[FEATURES];
                    for (int i = 0; i < FEATURES; i++) avg[i] = median(sampleList, i);
                    calibFeat[calibCount] = avg;
                    calibTargetX[calibCount] = CAL_X[calibIndex];
                    calibTargetY[calibCount] = CAL_Y[calibIndex];
                    Log.i(TAG, String.format(Locale.US,
                            "CAL %d/%d n=%d feat=[%.3f,%.3f] target=(%.2f,%.2f)",
                            calibIndex + 1, CAL_TOTAL, sampleList.size(),
                            avg[0], avg[1],
                            CAL_X[calibIndex], CAL_Y[calibIndex]));
                    calibCount++;
                    calibIndex++;
                    if (calibIndex >= CAL_TOTAL) {
                        if (solveCalibration()) {
                            phase = PHASE_TRACK;
                            calibProgress = 1f;
                            trackInit = false;
                            lastFaceSeenMs = now;
                            Log.i(TAG, String.format(Locale.US,
                                    "CAL DONE wx=[%.4f,%.4f,%.4f] wy=[%.4f,%.4f,%.4f]",
                                    wX[0], wX[1], wX[2], wY[0], wY[1], wY[2]));
                        } else {
                            phase = PHASE_WAIT_START;
                            errorText = "校准求解失败，请点击重试";
                            Log.i(TAG, "CAL solve failed");
                        }
                    } else {
                        phase = PHASE_CAL_SETTLE;
                        phaseStartMs = now;
                        calibProgress = 0f;
                        sampleList.clear();
                    }
                } else if (elapsed > CAL_SAMPLE_MS + 2500L) {
                    phase = PHASE_WAIT_START;
                    calibIndex = 0;
                    calibCount = 0;
                    calibProgress = 0f;
                    errorText = "校准超时：人脸检测不稳定，请正对平板后重试";
                    Log.i(TAG, "CAL timeout face unstable");
                }
            }
            return;
        }
        if (ph == PHASE_TRACK) {
            if (feat != null && calibrated) {
                float rx = predict(feat, wX);
                float ry = predict(feat, wY);
                rx = clamp01(rx);
                ry = clamp01(ry);
                gazeRawX = rx;
                gazeRawY = ry;
                if (!trackInit) {
                    smoothX = rx;
                    smoothY = ry;
                    trackInit = true;
                } else {
                    float dx = rx - smoothX, dy = ry - smoothY;
                    float dist = (float) Math.hypot(dx, dy);
                    float alpha = dist > 0.12f ? 0.18f : 0.06f;
                    float ndx = dx * alpha, ndy = dy * alpha;
                    if (Math.abs(ndx) < 0.004f) ndx = 0f;
                    if (Math.abs(ndy) < 0.004f) ndy = 0f;
                    if (ndx > 0.045f) ndx = 0.045f;
                    if (ndx < -0.045f) ndx = -0.045f;
                    if (ndy > 0.045f) ndy = 0.045f;
                    if (ndy < -0.045f) ndy = -0.045f;
                    smoothX += ndx;
                    smoothY += ndy;
                }
                freeSmoothX = smoothX;
                freeSmoothY = smoothY;
                updateSnapAndDwell(now);
                if (snappedTarget >= 0) {
                    cursorNormX = TARGET_NORM_X[snappedTarget];
                    cursorNormY = TARGET_NORM_Y[snappedTarget];
                } else {
                    cursorNormX = smoothX;
                    cursorNormY = smoothY;
                }
                cursorActive = true;
                lastFaceSeenMs = now;
            } else {
                if (now - lastFaceSeenMs > 700L) {
                    cursorActive = false;
                    trackInit = false;
                }
                if (now - lastFaceSeenMs > 300L && snappedTarget >= 0) {
                    dwellProgress = 0f;
                    dwellStartMs = 0L;
                }
            }
        }
    }

    private void updateSnapAndDwell(long now) {
        int vw = gazeView.getViewWidth();
        int vh = gazeView.getViewHeight();
        if (vw <= 0 || vh <= 0) return;
        float enterPx = SNAP_ENTER_DP * density;
        float fx = freeSmoothX * vw, fy = freeSmoothY * vh;
        if (snappedTarget >= 0) {
            float tx = TARGET_NORM_X[snappedTarget] * vw;
            float ty = TARGET_NORM_Y[snappedTarget] * vh;
            float d = (float) Math.hypot(fx - tx, fy - ty);
            if (d > enterPx * SNAP_RELEASE_FACTOR) {
                Log.i(TAG, String.format(Locale.US, "GAZE RELEASE target=%d d=%.0f",
                        snappedTarget, d));
                snappedTarget = -1;
                dwellProgress = 0f;
                dwellStartMs = 0L;
                dwellClicked = false;
            } else {
                if (!dwellClicked) {
                    if (dwellStartMs <= 0L) dwellStartMs = now;
                    dwellProgress = Math.min(1f, (now - dwellStartMs) / (float) DWELL_CLICK_MS);
                    if (dwellProgress >= 1f) {
                        dwellClicked = true;
                        lastClicked = snappedTarget;
                        clickFlashUntil = now + CLICK_FLASH_MS;
                        Log.i(TAG, "GAZE CLICK target=" + (char) ('A' + snappedTarget)
                                + " (" + snappedTarget + ")");
                    }
                } else {
                    dwellProgress = 1f;
                }
                return;
            }
        }
        int best = -1;
        float bestD = enterPx;
        for (int i = 0; i < TARGET_NORM_X.length; i++) {
            float tx = TARGET_NORM_X[i] * vw;
            float ty = TARGET_NORM_Y[i] * vh;
            float d = (float) Math.hypot(fx - tx, fy - ty);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        if (best >= 0) {
            snappedTarget = best;
            dwellStartMs = now;
            dwellProgress = 0f;
            dwellClicked = false;
            Log.i(TAG, String.format(Locale.US, "GAZE SNAP target=%d d=%.0f", best, bestD));
        }
    }

    private boolean solveCalibration() {
        if (calibCount < 6) return false;
        for (int i = 0; i < FEATURES; i++) {
            double sum = 0.0;
            for (int p = 0; p < calibCount; p++) sum += calibFeat[p][i];
            featMean[i] = sum / calibCount;
            double var = 0.0;
            for (int p = 0; p < calibCount; p++) {
                double d = calibFeat[p][i] - featMean[i];
                var += d * d;
            }
            featStd[i] = Math.max(0.02, Math.sqrt(var / calibCount));
        }
        int P = FEATURES + 1;
        double[][] ata = new double[P][P];
        double[] atx = new double[P];
        double[] aty = new double[P];
        for (int p = 0; p < calibCount; p++) {
            double[] z = normalizedVector(calibFeat[p]);
            for (int i = 0; i < P; i++) {
                for (int j = 0; j < P; j++) ata[i][j] += z[i] * z[j];
                atx[i] += z[i] * calibTargetX[p];
                aty[i] += z[i] * calibTargetY[p];
            }
        }
        for (int i = 1; i < P; i++) ata[i][i] += 2.0;
        double[] sx = solveLinear(ata, atx);
        double[] sy = solveLinear(ata, aty);
        if (sx == null || sy == null) return false;
        System.arraycopy(sx, 0, wX, 0, P);
        System.arraycopy(sy, 0, wY, 0, P);
        for (int i = 0; i < P; i++) {
            calibWX[i] = (float) sx[i];
            calibWY[i] = (float) sy[i];
        }
        double err = 0.0;
        for (int p = 0; p < calibCount; p++) {
            float px = predict(calibFeat[p], wX);
            float py = predict(calibFeat[p], wY);
            err += Math.abs(px - calibTargetX[p]) + Math.abs(py - calibTargetY[p]);
        }
        calibFitError = (float) (err / (2.0 * calibCount));
        calibrated = true;
        // 一次性输出 9 点校准特征与残差，避免被 frame 日志冲掉
        StringBuilder sb = new StringBuilder("CAL DATA");
        for (int p = 0; p < calibCount; p++) {
            sb.append(String.format(Locale.US, " [%.2f,%.2f]->(%.2f,%.2f)",
                    calibFeat[p][0], calibFeat[p][1], calibTargetX[p], calibTargetY[p]));
        }
        sb.append(String.format(Locale.US, " fitErr=%.3f", calibFitError));
        Log.i(TAG, sb.toString());
        return true;
    }

    private double[] normalizedVector(float[] feat) {
        double[] z = new double[FEATURES + 1];
        z[0] = 1.0;
        for (int i = 0; i < FEATURES; i++) {
            double zi = (feat[i] - featMean[i]) / featStd[i];
            if (zi > 2.0) zi = 2.0;
            if (zi < -2.0) zi = -2.0;
            z[i + 1] = zi;
        }
        return z;
    }

    private float predict(float[] feat, double[] w) {
        double[] z = normalizedVector(feat);
        double v = 0.0;
        for (int i = 0; i <= FEATURES; i++) v += w[i] * z[i];
        return (float) v;
    }

    /** 高斯消元解 A x = b（带部分主元），A/b 会拷贝后计算。 */
    private static double[] solveLinear(double[][] A0, double[] b0) {
        int n = b0.length;
        double[][] A = new double[n][n];
        double[] b = new double[n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(A0[i], 0, A[i], 0, n);
            b[i] = b0[i];
        }
        for (int col = 0; col < n; col++) {
            int piv = col;
            for (int r = col + 1; r < n; r++) {
                if (Math.abs(A[r][col]) > Math.abs(A[piv][col])) piv = r;
            }
            if (Math.abs(A[piv][col]) < 1e-9) return null;
            if (piv != col) {
                double[] tmp = A[piv]; A[piv] = A[col]; A[col] = tmp;
                double tb = b[piv]; b[piv] = b[col]; b[col] = tb;
            }
            double div = A[col][col];
            for (int j = col; j < n; j++) A[col][j] /= div;
            b[col] /= div;
            for (int r = 0; r < n; r++) {
                if (r == col) continue;
                double f = A[r][col];
                if (f == 0.0) continue;
                for (int j = col; j < n; j++) A[r][j] -= f * A[col][j];
                b[r] -= f * b[col];
            }
        }
        return b;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private void startCalibration() {
        Handler h = cameraHandler;
        if (h == null) return;
        h.post(new Runnable() {
            @Override public void run() {
                if (!running) return;
                if (!modelReady) {
                    errorText = "模型仍在加载，请稍候再试";
                    return;
                }
                phase = PHASE_CAL_SETTLE;
                calibIndex = 0;
                calibCount = 0;
                phaseStartMs = SystemClock.uptimeMillis();
                calibProgress = 0f;
                errorText = "";
                calibrated = false;
                cursorActive = false;
                snappedTarget = -1;
                dwellProgress = 0f;
                dwellStartMs = 0L;
                dwellClicked = false;
                lastClicked = -1;
                clickFlashUntil = 0L;
                trackInit = false;
                featSmoothInit = false;
                featHistCount = 0;
                featHistPos = 0;
                sampleList.clear();
                Log.i(TAG, "CAL START");
            }
        });
    }

    private void updateFps(long now) {
        if (fpsWindowStart == 0L) fpsWindowStart = now;
        fpsFrameCount++;
        long dt = now - fpsWindowStart;
        if (dt >= 1000L) {
            fps = fpsFrameCount * 1000f / dt;
            fpsFrameCount = 0;
            fpsWindowStart = now;
        }
    }

    private void debugLog(long now, int nLandmarks, float[] feat) {
        if (now - lastLogMs < 700L) return;
        lastLogMs = now;
        if (nLandmarks != lastLoggedLandmarks) {
            lastLoggedLandmarks = nLandmarks;
            Log.i(TAG, "face landmarks=" + nLandmarks);
        }
        String fs = feat == null ? "feat=null" : String.format(Locale.US,
                "f=[%.3f,%.3f]", feat[0], feat[1]);
        Log.i(TAG, String.format(Locale.US,
                "frame phase=%d cal=%d face=%s %s raw=(%.3f,%.3f) cur=(%.3f,%.3f) snap=%d dwell=%.2f fps=%.1f cost=%dms",
                phase, calibIndex, facePresent ? "1" : "0", fs,
                gazeRawX, gazeRawY, cursorNormX, cursorNormY,
                snappedTarget, dwellProgress, fps, lastInferCostMs));
    }

    private void maybePostUi() {
        long now = SystemClock.uptimeMillis();
        if (now - lastUiPostMs < 60L) return;
        lastUiPostMs = now;
        runOnUiThread(new Runnable() {
            @Override public void run() { gazeView.invalidate(); }
        });
    }
    private long lastUiPostMs = 0L;

    /**
     * YUV 直接转正向横屏位图（1280x720）。裸相机帧本身已是横屏正向，
     * 之前手势页的 yuvToBitmap 是额外逆时针转了 90° 的竖幅；这里保持原始横屏给 FaceLandmarker。
     */
    private Bitmap yuvToUprightBitmap(Image image, int w, int h) {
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
        int outW = w;
        int outH = h;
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
            int row0 = y * outW;
            int row1 = (y + 1 < h) ? (y + 1) * outW : row0;
            for (int x = 0; x < w; x += 2) {
                int uvX = x / 2;
                int u = (uRow[uvX * uPixStride] & 0xFF) - 128;
                int v = (vRow[uvX * vPixStride] & 0xFF) - 128;
                int rTerm = (1436 * v) >> 10;
                int gTerm = -((352 * u + 731 * v) >> 10);
                int bTerm = (1815 * u) >> 10;
                int y00 = (yRow0[x] & 0xFF);
                out[row0 + x] = pack(y00, rTerm, gTerm, bTerm);
                if (x + 1 < w) {
                    int y01 = (yRow0[x + 1] & 0xFF);
                    out[row0 + x + 1] = pack(y01, rTerm, gTerm, bTerm);
                }
                if (y + 1 < h) {
                    int y10 = (yRow1[x] & 0xFF);
                    out[row1 + x] = pack(y10, rTerm, gTerm, bTerm);
                    if (x + 1 < w) {
                        int y11 = (yRow1[x + 1] & 0xFF);
                        out[row1 + x + 1] = pack(y11, rTerm, gTerm, bTerm);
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
                        if (faceLandmarker != null) {
                            try { faceLandmarker.close(); } catch (Throwable ignored) { }
                            faceLandmarker = null;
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
        phase = PHASE_WAIT_START;
        cursorActive = false;
        facePresent = false;
        calibrProgressReset();
        fps = 0f;
        fpsFrameCount = 0;
        fpsWindowStart = 0L;
        runOnUiThread(new Runnable() {
            @Override public void run() { gazeView.invalidate(); }
        });
    }

    private void calibrProgressReset() {
        calibIndex = 0;
        calibProgress = 0f;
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

    /** 全屏视线光标实验画布。 */
    private class GazeView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorCore = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rawPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF tmpRect = new RectF();
        private final RectF arcRect = new RectF();
        private final RectF recalRect = new RectF();
        private volatile int viewW, viewH;

        GazeView(Context context) {
            super(context);
            bgPaint.setColor(Color.parseColor("#0B1220"));
            gridPaint.setStyle(Paint.Style.STROKE);
            gridPaint.setStrokeWidth(2f * density);
            gridPaint.setColor(Color.argb(26, 148, 163, 184));
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(4f * density);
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
            rawPaint.setColor(Color.argb(135, 226, 232, 240));
            rawPaint.setStyle(Paint.Style.FILL);
        }

        int getViewWidth() { return viewW; }
        int getViewHeight() { return viewH; }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            viewW = w;
            viewH = h;
        }

        private void drawPill(Canvas canvas, float x, float y, String text, float sizeDp) {
            textPaint.setTextSize(sizeDp * density);
            textPaint.setTextAlign(Paint.Align.LEFT);
            float tw = textPaint.measureText(text);
            float pad = 14f * density;
            float h = 42f * density;
            tmpRect.set(x, y, x + tw + pad * 2, y + h);
            pillPaint.setColor(Color.argb(165, 15, 23, 42));
            canvas.drawRoundRect(tmpRect, 18f * density, 18f * density, pillPaint);
            canvas.drawText(text, x + pad, y + h * 0.68f, textPaint);
        }

        @Override public boolean onTouchEvent(MotionEvent ev) {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                int ph = phase;
                if (ph == PHASE_WAIT_START) {
                    startCalibration();
                    return true;
                }
                if (ph == PHASE_TRACK && recalRect.contains(ev.getX(), ev.getY())) {
                    startCalibration();
                    return true;
                }
            }
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            float d = density;
            canvas.drawRect(0, 0, w, h, bgPaint);
            int stepX = Math.max(1, w / 12);
            int stepY = Math.max(1, h / 8);
            for (int x = stepX; x < w; x += stepX) canvas.drawLine(x, 0, x, h, gridPaint);
            for (int y = stepY; y < h; y += stepY) canvas.drawLine(0, y, w, y, gridPaint);

            int ph = phase;
            long now = SystemClock.uptimeMillis();
            if (ph == PHASE_WAIT_START) {
                drawWaitStart(canvas, w, h, d);
            } else if (ph == PHASE_CAL_SETTLE || ph == PHASE_CAL_SAMPLE) {
                drawCalibration(canvas, w, h, d);
            } else {
                drawTracking(canvas, w, h, d, now);
            }

            if (errorText != null && !errorText.isEmpty()) {
                drawPill(canvas, 22f * d, 132f * d, "提示: " + errorText, 16f);
            }
            // 右上角调试预览（送入模型的正向位图）
            Bitmap prev = debugPreview;
            if (prev != null) {
                float pw = 176f * d;
                float phh = pw * prev.getHeight() / (float) prev.getWidth();
                float px0 = w - pw - 24f * d;
                float py0 = 76f * d;
                tmpRect.set(px0, py0, px0 + pw, py0 + phh);
                pillPaint.setColor(Color.argb(220, 15, 23, 42));
                canvas.drawRoundRect(tmpRect, 12f * d, 12f * d, pillPaint);
                canvas.save();
                canvas.clipRect(tmpRect);
                canvas.drawBitmap(prev, null, tmpRect, null);
                canvas.restore();
            }
        }

        private void drawWaitStart(Canvas canvas, int w, int h, float d) {
            drawPill(canvas, 22f * d, 24f * d, "视线光标实验 · 前置摄像头 + 虹膜特征", 19f);
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float cw = Math.min(w * 0.7f, 620f * d);
            float chh = 230f * d;
            tmpRect.set(cx - cw / 2, cy - chh / 2, cx + cw / 2, cy + chh / 2);
            pillPaint.setColor(Color.argb(190, 15, 23, 42));
            canvas.drawRoundRect(tmpRect, 22f * d, 22f * d, pillPaint);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(28f * d);
            canvas.drawText("9 点视线校准", cx, cy - 62f * d, textPaint);
            textPaint.setTextSize(17f * d);
            textPaint.setColor(Color.parseColor("#CBD5E1"));
            canvas.drawText("正对平板坐好，头部尽量保持不动", cx, cy - 18f * d, textPaint);
            canvas.drawText("依次注视屏幕上的蓝色亮点，每个约 2 秒", cx, cy + 12f * d, textPaint);
            canvas.drawText("戴眼镜也可测试，尽量避开镜片反光", cx, cy + 42f * d, textPaint);
            textPaint.setTextSize(20f * d);
            textPaint.setColor(Color.parseColor("#93C5FD"));
            canvas.drawText("点击屏幕任意位置开始", cx, cy + 90f * d, textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setColor(Color.parseColor("#E2E8F0"));
        }

        private void drawCalibration(Canvas canvas, int w, int h, float d) {
            int idx = calibIndex;
            drawPill(canvas, 22f * d, 24f * d,
                    String.format(Locale.US, "校准 %d/%d · 注视高亮点，保持头部不动", idx + 1, CAL_TOTAL), 19f);
            for (int i = 0; i < CAL_TOTAL; i++) {
                float x = CAL_X[i] * w;
                float y = CAL_Y[i] * h;
                if (i < idx) {
                    ringPaint.setStyle(Paint.Style.FILL);
                    ringPaint.setColor(Color.argb(90, 100, 116, 139));
                    canvas.drawCircle(x, y, 8f * d, ringPaint);
                } else if (i == idx) {
                    float pulse = 1f + 0.06f * (float) Math.sin(SystemClock.uptimeMillis() / 160.0);
                    ringPaint.setStyle(Paint.Style.FILL);
                    ringPaint.setColor(Color.argb(50, 43, 107, 255));
                    canvas.drawCircle(x, y, 38f * d * pulse, ringPaint);
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setColor(Color.parseColor("#2B6BFF"));
                    ringPaint.setStrokeWidth(8f * d);
                    canvas.drawCircle(x, y, 24f * d, ringPaint);
                    ringPaint.setColor(Color.argb(190, 147, 197, 253));
                    ringPaint.setStrokeWidth(5f * d);
                    arcRect.set(x - 36f * d, y - 36f * d, x + 36f * d, y + 36f * d);
                    canvas.drawArc(arcRect, -90f, 360f * calibProgress, false, ringPaint);
                    ringPaint.setStyle(Paint.Style.FILL);
                    ringPaint.setColor(Color.WHITE);
                    canvas.drawCircle(x, y, 9f * d, ringPaint);
                    textPaint.setTextAlign(Paint.Align.CENTER);
                    textPaint.setTextSize(15f * d);
                    textPaint.setColor(Color.parseColor("#93C5FD"));
                    float ty = y > h * 0.75f ? y - 52f * d : y + 58f * d;
                    canvas.drawText("看这里", x, ty, textPaint);
                    textPaint.setTextAlign(Paint.Align.LEFT);
                    textPaint.setColor(Color.parseColor("#E2E8F0"));
                } else {
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setColor(Color.argb(100, 148, 163, 184));
                    ringPaint.setStrokeWidth(3f * d);
                    canvas.drawCircle(x, y, 18f * d, ringPaint);
                }
            }
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(16f * d);
            textPaint.setColor(Color.parseColor("#94A3B8"));
            canvas.drawText(facePresent ? "已检测到人脸" : "未检测到人脸，请正对平板",
                    w * 0.5f, h - 30f * d, textPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setColor(Color.parseColor("#E2E8F0"));
        }

        private void drawTracking(Canvas canvas, int w, int h, float d, long now) {
            drawPill(canvas, 22f * d, 24f * d,
                    "视线光标 · 看哪里光标去哪里 · A~D 停留 0.9s 确认", 19f);
            String recalText = "重新校准";
            textPaint.setTextSize(16f * d);
            float rtw = textPaint.measureText(recalText);
            float rw = rtw + 28f * d;
            recalRect.set(22f * d, 78f * d, 22f * d + rw, 78f * d + 42f * d);
            pillPaint.setColor(Color.argb(150, 15, 23, 42));
            canvas.drawRoundRect(recalRect, 18f * d, 18f * d, pillPaint);
            textPaint.setTextAlign(Paint.Align.LEFT);
            textPaint.setColor(Color.parseColor("#93C5FD"));
            canvas.drawText(recalText, 22f * d + 14f * d, 78f * d + 28.5f * d, textPaint);
            textPaint.setColor(Color.parseColor("#E2E8F0"));

            float tr = 52f * d;
            int snap = snappedTarget;
            boolean clickFlash = lastClicked >= 0 && now < clickFlashUntil;
            for (int i = 0; i < TARGET_NORM_X.length; i++) {
                float tx = TARGET_NORM_X[i] * w;
                float ty = TARGET_NORM_Y[i] * h;
                boolean locked = (i == snap);
                boolean flashed = clickFlash && i == lastClicked;
                if (locked) {
                    ringPaint.setStyle(Paint.Style.FILL);
                    int fillCol = flashed ? Color.argb(90, 34, 197, 94) : Color.argb(70, 43, 107, 255);
                    ringPaint.setColor(fillCol);
                    canvas.drawCircle(tx, ty, tr, ringPaint);
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setColor(flashed ? Color.parseColor("#22C55E") : Color.parseColor("#2B6BFF"));
                    ringPaint.setStrokeWidth(9f * d);
                    canvas.drawCircle(tx, ty, tr, ringPaint);
                    ringPaint.setColor(Color.parseColor("#93C5FD"));
                    ringPaint.setStrokeWidth(4f * d);
                    canvas.drawCircle(tx, ty, tr * 0.72f, ringPaint);
                    // 停留进度环
                    if (dwellProgress > 0f) {
                        ringPaint.setColor(flashed ? Color.parseColor("#BBF7D0") : Color.WHITE);
                        ringPaint.setStrokeWidth(6f * d);
                        arcRect.set(tx - tr - 15f * d, ty - tr - 15f * d,
                                tx + tr + 15f * d, ty + tr + 15f * d);
                        canvas.drawArc(arcRect, -90f, 360f * dwellProgress, false, ringPaint);
                    }
                } else {
                    ringPaint.setStyle(Paint.Style.STROKE);
                    ringPaint.setColor(Color.argb(115, 148, 163, 184));
                    ringPaint.setStrokeWidth(4f * d);
                    canvas.drawCircle(tx, ty, tr, ringPaint);
                }
                textPaint.setTextAlign(Paint.Align.CENTER);
                textPaint.setTextSize(18f * d);
                textPaint.setColor(locked ? Color.WHITE : Color.parseColor("#94A3B8"));
                canvas.drawText(String.valueOf((char) ('A' + i)), tx, ty + 7f * d, textPaint);
                ringPaint.setColor(Color.argb(115, 148, 163, 184));
                ringPaint.setStrokeWidth(4f * d);
            }
            textPaint.setColor(Color.parseColor("#E2E8F0"));

            // 原始视线灰点（仅调试对照）
            if (facePresent) {
                canvas.drawCircle(gazeRawX * w, gazeRawY * h, 7f * d, rawPaint);
            }
            // 平滑光标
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
            }
            if (clickFlash) {
                textPaint.setTextAlign(Paint.Align.CENTER);
                textPaint.setTextSize(34f * d);
                textPaint.setColor(Color.parseColor("#22C55E"));
                canvas.drawText("已点击 " + (char) ('A' + lastClicked), w * 0.5f, 128f * d, textPaint);
                textPaint.setTextAlign(Paint.Align.LEFT);
                textPaint.setColor(Color.parseColor("#E2E8F0"));
            }
            drawPill(canvas, 22f * d, h - 54f * d,
                    "人脸: " + (facePresent ? "有" : "无")
                            + " · 校准: " + (calibrated ? "完成" : "未完成")
                            + " · 停留: " + String.format(Locale.US, "%.0f%%", dwellProgress * 100f)
                            + " · " + String.format(Locale.US, "%.1f", fps) + " fps",
                    16f);
        }
    }
}
