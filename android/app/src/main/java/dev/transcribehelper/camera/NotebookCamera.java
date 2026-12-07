package dev.transcribehelper.camera;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.hardware.camera2.CameraCharacteristics;
import android.os.Handler;
import android.util.Log;
import android.util.Size;
import android.util.SizeF;
import android.view.Display;

import androidx.activity.ComponentActivity;
import androidx.annotation.OptIn;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.CameraState;
import androidx.camera.core.ExperimentalCameraInfo;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.ZoomState;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.lifecycle.Observer;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

final class NotebookCamera {
    interface Listener {
        void onReady(boolean hasFlash, boolean hasUltraWide, boolean ultraWide);
        void onError();
        void onFrame(byte[] jpeg);
    }

    private static final String TAG = "NotebookCamera";
    private static final int MAX_SIDE = 1568;
    private static final int MIN_SIDE = 280;
    private static final long ULTRA_WIDE_TIMEOUT_MS = 5_000;

    private final ComponentActivity activity;
    private final PreviewView previewView;
    private final Listener listener;
    private final Executor mainExecutor;
    private final Handler mainHandler;
    private final ExecutorService analyzerExecutor = Executors.newSingleThreadExecutor();

    // Lifecycle methods run on main. The analyzer shares only the request state below.
    private boolean started;
    private boolean closed;
    private ProcessCameraProvider provider;
    private Camera camera;
    private Preview preview;
    private ImageAnalysis analysis;
    private Observer<CameraState> cameraObserver;
    private Runnable ultraWideTimeout;

    private final Object requestLock = new Object();
    private int session;
    private int analysisRevision;
    private boolean analyzing;
    private boolean frameRequested;

    NotebookCamera(ComponentActivity activity, PreviewView preview, Listener listener) {
        this.activity = activity;
        this.previewView = preview;
        this.listener = listener;
        this.mainExecutor = activity.getMainExecutor();
        this.mainHandler = new Handler(activity.getMainLooper());
    }

    void start(boolean ultraWide) {
        start(ultraWide, true);
    }

    private void start(boolean ultraWide, boolean checkUltraWide) {
        if (started || closed) return;
        started = true;
        final int binding;
        synchronized (requestLock) {
            binding = ++session;
        }

        try {
            ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(activity);
            future.addListener(() -> bind(future, binding, ultraWide, checkUltraWide), mainExecutor);
        } catch (RuntimeException e) {
            startFailed(binding, false, e);
        }
    }

    @OptIn(markerClass = ExperimentalCameraInfo.class)
    private void bind(ListenableFuture<ProcessCameraProvider> future, int binding,
                      boolean ultraWide, boolean checkUltraWide) {
        if (!isCurrent(binding)) return;
        try {
            provider = future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            startFailed(binding, false, e);
            return;
        } catch (ExecutionException | RuntimeException e) {
            startFailed(binding, false, e);
            return;
        }

        CameraSelector selector = CameraSelector.DEFAULT_BACK_CAMERA;
        CameraSelector widerCamera = null;
        float minZoom = 1f;
        if (checkUltraWide) {
            try {
                CameraInfo back = provider.getCameraInfo(selector);
                ZoomState zoom = back.getZoomState().getValue();
                if (zoom != null && zoom.getMinZoomRatio() < 1f) {
                    minZoom = zoom.getMinZoomRatio();
                } else {
                    widerCamera = findWiderCamera(back);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not check ultrawide support", e);
            }
        }

        boolean hasUltraWide = minZoom < 1f || widerCamera != null;
        boolean useUltraWide = ultraWide && hasUltraWide;
        if (useUltraWide && widerCamera != null) selector = widerCamera;
        try {
            preview = new Preview.Builder().build();
            analysis = new ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageRotationEnabled(false)
                    .setResolutionSelector(new ResolutionSelector.Builder()
                            .setResolutionStrategy(new ResolutionStrategy(new Size(1600, 1200),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                            .build())
                    .build();
            updateTargetRotation();
            preview.setSurfaceProvider(previewView.getSurfaceProvider());
            analysis.setAnalyzer(analyzerExecutor, image -> analyze(image, binding));
            camera = provider.bindToLifecycle(activity, selector, preview, analysis);
        } catch (RuntimeException e) {
            startFailed(binding, useUltraWide, e);
            return;
        }

        if (useUltraWide) {
            ultraWideTimeout = () -> startFailed(binding, true,
                    new TimeoutException("Timed out starting ultrawide camera"));
            mainHandler.postDelayed(ultraWideTimeout, ULTRA_WIDE_TIMEOUT_MS);
        }
        cameraObserver = state -> onCameraState(binding, state);
        camera.getCameraInfo().getCameraState().observe(activity, cameraObserver);
        if (!isCurrent(binding)) return;
        if (useUltraWide) confirmUltraWide(binding, minZoom);
        else listener.onReady(camera.getCameraInfo().hasFlashUnit(), hasUltraWide, false);
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private CameraSelector findWiderCamera(CameraInfo back) {
        Camera2CameraInfo backInfo = Camera2CameraInfo.from(back);
        double widest = horizontalFieldOfViewRatio(backInfo);
        if (widest == 0) return null;

        CameraSelector selector = null;
        // Available CameraX cameras can be bound directly; hidden physical IDs cannot.
        for (CameraInfo candidate : provider.getAvailableCameraInfos()) {
            Camera2CameraInfo info = Camera2CameraInfo.from(candidate);
            if (backInfo.getCameraId().equals(info.getCameraId())
                    || !Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK)
                            .equals(info.getCameraCharacteristic(CameraCharacteristics.LENS_FACING))) continue;
            double fieldOfView = horizontalFieldOfViewRatio(info);
            if (fieldOfView > widest) {
                widest = fieldOfView;
                selector = candidate.getCameraSelector();
            }
        }
        return selector;
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static double horizontalFieldOfViewRatio(Camera2CameraInfo info) {
        SizeF sensor = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        float[] focalLengths = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        // A single focal length lets us compare fields of view without guessing the default lens.
        if (sensor == null || !(sensor.getWidth() > 0) || !Float.isFinite(sensor.getWidth())
                || focalLengths == null || focalLengths.length != 1
                || !(focalLengths[0] > 0) || !Float.isFinite(focalLengths[0])) return 0;
        return sensor.getWidth() / (double) focalLengths[0];
    }

    private void confirmUltraWide(int binding, float zoomRatio) {
        ListenableFuture<Void> zoom;
        try {
            // On a separate camera, confirming 1× also waits for its first capture result.
            zoom = camera.getCameraControl().setZoomRatio(zoomRatio);
        } catch (RuntimeException e) {
            startFailed(binding, true, e);
            return;
        }
        zoom.addListener(() -> {
            if (!isCurrent(binding)) return;
            try {
                zoom.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                startFailed(binding, true, e);
                return;
            } catch (ExecutionException | CancellationException e) {
                startFailed(binding, true, e);
                return;
            }
            clearUltraWideTimeout();
            listener.onReady(camera.getCameraInfo().hasFlashUnit(), true, true);
        }, mainExecutor);
    }

    private boolean isCurrent(int binding) {
        return started && session == binding;
    }

    private void clearUltraWideTimeout() {
        if (ultraWideTimeout == null) return;
        mainHandler.removeCallbacks(ultraWideTimeout);
        ultraWideTimeout = null;
    }

    private void startFailed(int binding, boolean retryMain, Throwable error) {
        if (!isCurrent(binding)) return;
        Log.w(TAG, retryMain ? "Could not start ultrawide camera; retrying main camera"
                : "Could not start camera", error);
        stop();
        // Unbinding resets CameraX zoom. Retry main once with ultrawide disabled.
        if (retryMain) start(false, false);
        else listener.onError();
    }

    private void onCameraState(int binding, CameraState state) {
        if (!isCurrent(binding) || state == null) return;
        CameraState.StateError error = state.getError();
        if (error == null) return;
        int code = error.getCode();
        if (code == CameraState.ERROR_CAMERA_IN_USE || code == CameraState.ERROR_MAX_CAMERAS_IN_USE
                || code == CameraState.ERROR_OTHER_RECOVERABLE_ERROR) return;
        Log.w(TAG, "Camera error " + code, error.getCause());
        startFailed(binding, ultraWideTimeout != null, error.getCause());
    }

    void stop() {
        if (!started) return;
        started = false;
        synchronized (requestLock) {
            session++;
            frameRequested = false;
        }
        clearUltraWideTimeout();

        if (camera != null) {
            if (cameraObserver != null) camera.getCameraInfo().getCameraState().removeObserver(cameraObserver);
            try {
                if (camera.getCameraInfo().hasFlashUnit()) camera.getCameraControl().enableTorch(false);
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not turn off torch before unbinding", e);
            }
            camera = null;
        }
        cameraObserver = null;
        if (analysis != null) analysis.clearAnalyzer();
        if (provider != null && preview != null && analysis != null) provider.unbind(preview, analysis);
        analysis = null;
        preview = null;
        provider = null;
    }

    void close() {
        if (closed) return;
        closed = true;
        try {
            stop();
        } finally {
            analyzerExecutor.shutdown();
        }
    }

    void setTorch(boolean enabled, Consumer<Boolean> completion) {
        if (camera == null || !camera.getCameraInfo().hasFlashUnit()) {
            completion.accept(false);
            return;
        }
        int binding = session;
        ListenableFuture<Void> future;
        try {
            future = camera.getCameraControl().enableTorch(enabled);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not change torch", e);
            completion.accept(false);
            return;
        }
        future.addListener(() -> {
            boolean success = false;
            if (session == binding) {
                try {
                    future.get();
                    success = true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | CancellationException e) {
                    Log.w(TAG, "Could not change torch", e);
                }
            }
            completion.accept(success);
        }, mainExecutor);
    }

    void setAnalyzing(boolean enabled) {
        synchronized (requestLock) {
            if (analyzing != enabled) {
                analyzing = enabled;
                analysisRevision++;
                frameRequested = false;
            }
        }
    }

    void requestFrame() {
        if (!started) return;
        updateTargetRotation();
        synchronized (requestLock) {
            if (analyzing) frameRequested = true;
        }
    }

    private void updateTargetRotation() {
        Display display = previewView.getDisplay();
        if (display != null) {
            if (preview != null) preview.setTargetRotation(display.getRotation());
            if (analysis != null) analysis.setTargetRotation(display.getRotation());
        }
    }

    private void analyze(ImageProxy image, int binding) {
        int revision = -1;
        byte[] jpeg = null;
        try (ImageProxy frame = image) {
            synchronized (requestLock) {
                if (session != binding || !analyzing || !frameRequested) return;
                // Keep the request latched during encoding so duplicate requests coalesce.
                revision = analysisRevision;
            }
            jpeg = encode(frame);
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "Could not process camera frame", e);
            jpeg = null;
        }

        synchronized (requestLock) {
            if (session != binding || analysisRevision != revision) return;
            frameRequested = false;
        }
        int completedRevision = revision;
        byte[] completed = jpeg;
        mainExecutor.execute(() -> {
            synchronized (requestLock) {
                if (session != binding || analysisRevision != completedRevision) return;
            }
            if (completed == null) listener.onError();
            else listener.onFrame(completed);
        });
    }

    private static byte[] encode(ImageProxy image) {
        Bitmap source = image.toBitmap();
        Bitmap output = source;
        try {
            int rotation = image.getImageInfo().getRotationDegrees();
            boolean sideways = rotation == 90 || rotation == 270;
            int width = sideways ? source.getHeight() : source.getWidth();
            int height = sideways ? source.getWidth() : source.getHeight();
            float scale = Math.min(MAX_SIDE / (float) Math.max(width, height),
                    Math.max(1f, MIN_SIDE / (float) Math.min(width, height)));
            int outWidth = Math.max(MIN_SIDE, Math.round(width * scale));
            int outHeight = Math.max(MIN_SIDE, Math.round(height * scale));
            if (rotation != 0 || outWidth != width || outHeight != height) {
                output = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(output);
                canvas.drawColor(Color.WHITE);
                Matrix transform = new Matrix();
                transform.setTranslate(-source.getWidth() / 2f, -source.getHeight() / 2f);
                transform.postRotate(rotation);
                transform.postScale(scale, scale);
                transform.postTranslate(outWidth / 2f, outHeight / 2f);
                canvas.drawBitmap(source, transform, new Paint(Paint.FILTER_BITMAP_FLAG));
            }
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            if (!output.compress(Bitmap.CompressFormat.JPEG, 85, jpeg)) {
                throw new IllegalStateException("JPEG compression failed");
            }
            return jpeg.toByteArray();
        } finally {
            if (output != source) output.recycle();
            source.recycle();
        }
    }
}
