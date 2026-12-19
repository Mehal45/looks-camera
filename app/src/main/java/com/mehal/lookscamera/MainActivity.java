package com.mehal.lookscamera;

import android.Manifest;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.camera.camera2.interop.Camera2CameraControl;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.CaptureRequestOptions;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.CameraEffect;
import androidx.camera.core.MirrorMode;
import androidx.camera.core.Preview;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.video.FileDescriptorOutputOptions;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.MediaStoreOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.view.PreviewView;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import androidx.camera.extensions.ExtensionMode;
import androidx.camera.extensions.ExtensionsManager;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import androidx.core.util.Consumer;
import androidx.lifecycle.Lifecycle;
import com.google.android.gms.tasks.Tasks;
import java.util.concurrent.atomic.AtomicBoolean;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentationResult;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions;

public class MainActivity extends ComponentActivity {
    private static final float WIDE = 2.39f;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;

    private PreviewView preview;
    private View frame, barTop, barBottom, flashOverlay, panel, shutter;
    private TextView flashBtn, evBtn, busy, recTime, modePhoto, modeVideo, modePortrait, modeMacro, modeNight;
    private boolean videoMode = false;
    /** Photo modes. */
    private static final int KIND_PHOTO = 0, KIND_PORTRAIT = 1, KIND_MACRO = 2, KIND_NIGHT = 3;
    private int kind = KIND_PHOTO;
    private ExtensionsManager extensions;
    /** True while the look is drawn live by the graphics chip (not in Night mode, which uses the phone's night processing). */
    private boolean effectActive;
    /** Portrait is using the phone's own portrait blur right now. */
    private boolean bokehActive;
    private boolean bokehFailed;
    /** Lens the portrait shot used, so the colour reference is framed the same. */
    private Lens bokehLens;
    /** Stabilization to ask for: 0 = preview+video (strongest), 1 = video only, 2 = optical only. */
    private int stabTry;
    private int stabMode = -1;
    private VideoCapture<Recorder> videoCap;
    private Recording recording;
    private CameraCharacteristicsHelper ch;
    private LinearLayout lensRow;

    /** One lens button: which camera to open and what zoom to set on it. */
    private static final class Lens {
        final String label, cameraId;
        final float zoom;
        Lens(String label, String cameraId, float zoom) { this.label = label; this.cameraId = cameraId; this.zoom = zoom; }
    }
    private final List<Lens> lenses = new java.util.ArrayList<>();
    private int lensIdx = 0;
    private boolean stabSupported;
    private ImageView thumb;
    private LinearLayout looksRow, sliders;

    private ProcessCameraProvider provider;
    private Camera camera;
    private ImageCapture capture;
    private boolean front = false;
    private int flashMode = ImageCapture.FLASH_MODE_OFF;
    private Look look;
    private LookProcessor gl;
    private boolean glFailed;
    private View strengthBox;
    private TextView strengthLabel;
    private SeekBar strengthBar;
    /** Set when another app opened this camera to take one photo or video for it. */
    private String captureAction;
    private final Updater updater = new Updater(this);
    private Uri captureOut;
    private Uri lastPhoto;
    private int rotation = Surface.ROTATION_0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.main);
        prefs = getSharedPreferences("looks", MODE_PRIVATE);
        look = Look.load(prefs, prefs.getString("look", "cinematic"));
        gl = new LookProcessor();
        gl.setLook(look.effective());
        gl.setDenoise(prefs.getBoolean("denoise", true));
        String act = getIntent() != null ? getIntent().getAction() : null;
        if (MediaStore.ACTION_IMAGE_CAPTURE.equals(act) || MediaStore.ACTION_VIDEO_CAPTURE.equals(act)) {
            captureAction = act;
            captureOut = getIntent().getParcelableExtra(MediaStore.EXTRA_OUTPUT);
        }

        preview = findViewById(R.id.preview);
        frame = findViewById(R.id.frame);
        barTop = findViewById(R.id.barTop);
        barBottom = findViewById(R.id.barBottom);
        flashOverlay = findViewById(R.id.flashOverlay);
        panel = findViewById(R.id.panel);
        shutter = findViewById(R.id.shutter);
        flashBtn = findViewById(R.id.flash);
        evBtn = findViewById(R.id.ev);
        busy = findViewById(R.id.busy);
        recTime = findViewById(R.id.recTime);
        modePhoto = findViewById(R.id.modePhoto);
        modeVideo = findViewById(R.id.modeVideo);
        modePortrait = findViewById(R.id.modePortrait);
        modeMacro = findViewById(R.id.modeMacro);
        modeNight = findViewById(R.id.modeNight);
        videoMode = prefs.getBoolean("video", false);
        kind = prefs.getInt("kind", KIND_PHOTO);
        if (kind == KIND_NIGHT) kind = KIND_PHOTO; // only offered once we know the phone supports it
        if (MediaStore.ACTION_IMAGE_CAPTURE.equals(captureAction)) videoMode = false;
        if (MediaStore.ACTION_VIDEO_CAPTURE.equals(captureAction)) videoMode = true;
        if (MediaStore.INTENT_ACTION_VIDEO_CAMERA.equals(act)) videoMode = true;
        if (captureAction != null) {
            modePhoto.setVisibility(View.GONE);
            modeVideo.setVisibility(View.GONE);
            modePortrait.setVisibility(View.GONE);
            modeMacro.setVisibility(View.GONE);
            kind = KIND_PHOTO;
        }
        modePhoto.setOnClickListener(v -> setKind(KIND_PHOTO));
        modePortrait.setOnClickListener(v -> setKind(KIND_PORTRAIT));
        modeMacro.setOnClickListener(v -> setKind(KIND_MACRO));
        modeNight.setOnClickListener(v -> setKind(KIND_NIGHT));
        modeVideo.setOnClickListener(v -> setMode(true));
        showMode();
        thumb = findViewById(R.id.thumb);
        looksRow = findViewById(R.id.looks);
        lensRow = findViewById(R.id.lensRow);
        sliders = findViewById(R.id.sliders);
        strengthBox = findViewById(R.id.strengthBox);
        strengthLabel = findViewById(R.id.strengthLabel);
        strengthBar = findViewById(R.id.strengthBar);
        findViewById(R.id.strengthMore).setOnClickListener(v -> {
            strengthBox.setVisibility(View.GONE);
            openPanel();
            View title = findViewById(R.id.panelTitle);
            panel.post(() -> panel.scrollTo(0, title.getTop())); // straight to this look's sliders
        });
        findViewById(R.id.strengthReset).setOnClickListener(v -> strengthBar.setProgress(100));

        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);

        // 4:3 viewfinder.
        frame.post(() -> {
            ViewGroup.LayoutParams lp = frame.getLayoutParams();
            lp.height = frame.getWidth() * 4 / 3;
            frame.setLayoutParams(lp);
            frame.post(this::updateBars);
        });

        buildLookChips();
        shutter.setOnClickListener(v -> {
            if (videoMode) toggleRecord();
            else takePhoto();
        });
        findViewById(R.id.flip).setOnClickListener(v -> {
            if (recording != null) return;
            front = !front;
            stabTry = 0;
            bindCamera();
            updateNightButton();
        });
        flashBtn.setOnClickListener(v -> cycleFlash());
        View.OnClickListener openSettings = v -> {
            openPanel();
            panel.scrollTo(0, 0);
        };
        evBtn.setOnClickListener(openSettings);
        findViewById(R.id.settings).setOnClickListener(openSettings);
        findViewById(R.id.done).setOnClickListener(v -> panel.setVisibility(View.GONE));
        findViewById(R.id.reset).setOnClickListener(v -> {
            Look.reset(prefs, look.id);
            look = Look.load(prefs, look.id);
            openPanel();
            applyPreviewLook();
        });
        thumb.setOnClickListener(v -> {
            if (recording != null || captureAction != null) return;
            startActivity(new Intent(this, GalleryActivity.class));
        });
        setupGestures();
        thumb.setClipToOutline(true);
        preview.getPreviewStreamState().observe(this, st -> {
            if (st == PreviewView.StreamState.STREAMING) applyPreviewLook();
        });

        // Photos come out the right way round even though the screen stays portrait.
        new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int deg) {
                if (deg == ORIENTATION_UNKNOWN) return;
                int r = deg >= 45 && deg < 135 ? Surface.ROTATION_270
                        : deg >= 135 && deg < 225 ? Surface.ROTATION_180
                        : deg >= 225 && deg < 315 ? Surface.ROTATION_90 : Surface.ROTATION_0;
                if (r != rotation) {
                    rotation = r;
                    if (capture != null) capture.setTargetRotation(r);
                    if (videoCap != null && recording == null) videoCap.setTargetRotation(r);
                }
            }
        }.enable();

        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera();
        else requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 1);
        TextView update = findViewById(R.id.update);
        update.setText("VERSION " + updater.versionName() + "  ·  CHECK FOR UPDATES");
        update.setOnClickListener(v -> updater.checkNow(update));
    }

    @Override
    protected void onResume() {
        super.onResume();
        updater.resume();
        // Offer a newer version from GitHub (not when another app just wants a quick photo).
        if (captureAction == null) updater.check();
        // Corner picture: the newest photo or video (also after deleting some in the gallery).
        worker.execute(() -> {
            Bitmap th = null;
            Uri newest = null;
            try {
                List<GalleryActivity.Item> items = GalleryActivity.load(this);
                if (!items.isEmpty()) {
                    newest = items.get(0).uri;
                    th = getContentResolver().loadThumbnail(newest, new Size(160, 160), null);
                }
            } catch (Exception ignored) {}
            final Bitmap b = th;
            final Uri u = newest;
            ui.post(() -> {
                lastPhoto = u;
                thumb.setImageBitmap(b);
            });
        });
    }

    @Override
    public void onRequestPermissionsResult(int code, @NonNull String[] perms, @NonNull int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera();
        else Toast.makeText(this, "Looks Camera needs the camera permission.", Toast.LENGTH_LONG).show();
    }

    // ---------------- camera ----------------

    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> f = ProcessCameraProvider.getInstance(this);
        f.addListener(() -> {
            try {
                provider = f.get();
                bindCamera();
                ListenableFuture<ExtensionsManager> ef = ExtensionsManager.getInstanceAsync(this, provider);
                ef.addListener(() -> {
                    try {
                        extensions = ef.get();
                        updateNightButton();
                        if (!videoMode && kind == KIND_PORTRAIT) bindCamera(); // now the phone's own blur can be used
                    } catch (Exception ignored) {}
                }, getMainExecutor());
            } catch (Exception e) {
                toast("Camera failed to start: " + e.getMessage());
            }
        }, getMainExecutor());
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void bindCamera() {
        bindCamera(false);
    }

    /** @param reference bind Portrait's plain camera for a moment, to shoot the colour reference */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void bindCamera(boolean reference) {
        if (provider == null) return;
        CameraSelector facing = front ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;
        List<CameraInfo> infos;
        try {
            infos = facing.filter(provider.getAvailableCameraInfos());
        } catch (Exception e) {
            infos = java.util.Collections.emptyList();
        }
        if (infos.isEmpty()) {
            toast("No " + (front ? "front" : "back") + " camera found.");
            front = !front;
            return;
        }
        buildLenses(infos);
        lensIdx = Math.max(0, Math.min(lenses.size() - 1, prefs.getInt(front ? "lensF" : "lensB", defaultLens())));
        final boolean macro = !videoMode && kind == KIND_MACRO;
        Lens pick = macro ? macroLens(infos) : lenses.get(lensIdx);
        bokehActive = false;
        boolean otherLens = false;
        if (reference && bokehLens != null) {
            otherLens = !bokehLens.cameraId.equals(pick.cameraId);
            pick = bokehLens;
        } else if (!videoMode && kind == KIND_PORTRAIT && !bokehFailed) {
            // Portrait: the phone's own blur, on the chosen lens or else on any lens that offers it.
            Lens b = findBokehLens(infos, pick);
            if (b != null) {
                otherLens = !b.cameraId.equals(pick.cameraId);
                pick = bokehLens = b;
                bokehActive = true;
            }
        }
        final Lens lens = pick;
        CameraInfo chosen = infos.get(0);
        for (CameraInfo ci : infos) if (Camera2CameraInfo.from(ci).getCameraId().equals(lens.cameraId)) chosen = ci;
        final String chosenId = Camera2CameraInfo.from(chosen).getCameraId();
        CameraSelector selector = only(chosenId);
        // Night: the phone's own multi-frame night processing (the look is still applied to the photo afterwards).
        final boolean night = !videoMode && kind == KIND_NIGHT && nightSupported(selector);
        if (night) selector = extensions.getExtensionEnabledCameraSelector(selector, ExtensionMode.NIGHT);
        if (bokehActive) selector = extensions.getExtensionEnabledCameraSelector(selector, ExtensionMode.BOKEH);
        final boolean phoneProcessing = night || bokehActive;
        ch = new CameraCharacteristicsHelper(Camera2CameraInfo.from(chosen));
        showLenses();
        if (macro || otherLens) lensRow.setVisibility(View.GONE);

        ResolutionSelector res = new ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(new ResolutionStrategy(reference ? new Size(2016, 1512) : new Size(4032, 3024),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build();

        Preview.Builder pb = new Preview.Builder().setResolutionSelector(new ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build());
        ImageCapture.Builder cb = new ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(res)
                .setJpegQuality(100)
                .setFlashMode(flashMode)
                .setTargetRotation(rotation);
        // Switch off the phone's own sharpening and keep its noise reduction light, so the app develops the photo.
        boolean dn = prefs.getBoolean("denoise", true);
        if (!phoneProcessing) {
            rawish(new Camera2Interop.Extender<>(pb), ch, dn);
            rawish(new Camera2Interop.Extender<>(cb), ch, dn);
        }
        if (macro && ch.has(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CaptureRequest.CONTROL_AF_MODE_MACRO)) {
            new Camera2Interop.Extender<>(pb).setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO);
            new Camera2Interop.Extender<>(cb).setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO);
        }

        // Stabilization (the S24's front camera has no optical stabilizer, so this is the electronic kind).
        stabSupported = false;
        stabMode = -1;
        final boolean wantStab = videoMode && prefs.getBoolean("stab", true);
        boolean previewStab = ch.has(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, STAB_PREVIEW);
        boolean videoStab = ch.has(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        boolean optical = ch.has(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        stabSupported = previewStab || videoStab || optical;
        if (wantStab) {
            if (stabTry == 0 && previewStab) stabMode = STAB_PREVIEW;
            else if (stabTry <= 1 && videoStab) stabMode = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON;
            try {
                if (stabMode == STAB_PREVIEW && Preview.getPreviewCapabilities(chosen).isStabilizationSupported()) {
                    pb.setPreviewStabilizationEnabled(true);
                }
            } catch (Exception ignored) {}
            if (stabMode != -1) watchStabilization(pb);
        }

        Preview p = pb.build();
        p.setSurfaceProvider(preview.getSurfaceProvider());
        provider.unbindAll();
        capture = null;
        videoCap = null;
        UseCaseGroup.Builder group = new UseCaseGroup.Builder().addUseCase(p);
        if (videoMode) {
            Recorder rec = new Recorder.Builder()
                    // Phones only promise stabilization up to 1080p; in 4K they may quietly leave it off.
                    .setQualitySelector(QualitySelector.from(stabMode != -1 ? Quality.FHD : Quality.UHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
                    .build();
            VideoCapture.Builder<Recorder> vb = new VideoCapture.Builder<>(rec)
                    .setMirrorMode(front && prefs.getBoolean("mirror", true) ? MirrorMode.MIRROR_MODE_ON_FRONT_ONLY : MirrorMode.MIRROR_MODE_OFF)
                    .setTargetRotation(rotation);
            try {
                if (stabMode == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                        && Recorder.getVideoCapabilities(chosen).isStabilizationSupported()) vb.setVideoStabilizationEnabled(true);
            } catch (Exception ignored) {}
            videoCap = vb.build();
            group.addUseCase(videoCap);
        } else {
            capture = cb.build();
            group.addUseCase(capture);
        }
        // The look, applied live on the graphics chip to the viewfinder (and to the video being recorded).
        effectActive = !phoneProcessing && !glFailed && gl.isReady();
        if (effectActive) {
            int targets = videoMode ? (CameraEffect.PREVIEW | CameraEffect.VIDEO_CAPTURE) : CameraEffect.PREVIEW;
            group.addEffect(new LookProcessor.Effect(gl, targets, err -> ui.post(() -> {
                if (glFailed) return;
                glFailed = true;
                bindCamera();
            })));
        }
        try {
            camera = provider.bindToLifecycle(this, selector, group.build());
        } catch (Exception e) {
            if (bokehActive) {
                bokehFailed = true; // use the app's own blur instead
                bindCamera();
                return;
            }
            if (!glFailed) {
                glFailed = true;
                bindCamera();
                return;
            }
            toast("Camera failed: " + e.getMessage());
            return;
        }
        camera.getCameraControl().setZoomRatio(lens.zoom);
        applyEv();
        applyPreviewLook();
    }

    /** CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION (named only from Android 13). */
    private static final int STAB_PREVIEW = 2;

    /** Checks on real frames that the phone is stabilizing; if it ignored the request, tries its next kind. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void watchStabilization(Preview.Builder pb) {
        new Camera2Interop.Extender<>(pb).setSessionCaptureCallback(new CameraCaptureSession.CaptureCallback() {
            int off = 0;
            boolean settled = false;

            @Override
            public void onCaptureCompleted(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
                if (settled) return;
                Integer m = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE);
                if (m == null) return;
                if (m != CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) { settled = true; return; }
                if (++off < 45) return;
                settled = true;
                ui.post(() -> {
                    if (!videoMode || recording != null || stabTry >= 2) return;
                    stabTry++;
                    bindCamera();
                });
            }
        });
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static CameraSelector only(String cameraId) {
        return new CameraSelector.Builder().addCameraFilter(list -> {
            List<CameraInfo> out = new java.util.ArrayList<>();
            for (CameraInfo ci : list) if (Camera2CameraInfo.from(ci).getCameraId().equals(cameraId)) out.add(ci);
            return out;
        }).build();
    }

    /** The lens to use for the phone's own portrait blur, or null if the phone doesn't offer it to apps. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private Lens findBokehLens(List<CameraInfo> infos, Lens wanted) {
        if (bokehSupported(wanted.cameraId)) return wanted;
        for (CameraInfo ci : infos) {
            String id = Camera2CameraInfo.from(ci).getCameraId();
            if (bokehSupported(id)) return new Lens("portrait", id, 1f);
        }
        return null;
    }

    private boolean bokehSupported(String cameraId) {
        try {
            return extensions != null && extensions.isExtensionAvailable(only(cameraId), ExtensionMode.BOKEH);
        } catch (Exception e) {
            return false;
        }
    }

    /** Shows the NIGHT button only on phones whose camera offers a night mode to apps. */
    private void updateNightButton() {
        boolean ok = captureAction == null && extensions != null && provider != null && nightSupported(
                front ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA);
        modeNight.setVisibility(ok ? View.VISIBLE : View.GONE);
    }

    private boolean nightSupported(CameraSelector s) {
        try {
            return extensions != null && extensions.isExtensionAvailable(s, ExtensionMode.NIGHT);
        } catch (Exception e) {
            return false;
        }
    }

    /** Macro: the lens that can focus closest, magnified 2x. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private Lens macroLens(List<CameraInfo> infos) {
        CameraInfo best = infos.get(0);
        float bestD = -1;
        for (CameraInfo ci : infos) {
            Float d = Camera2CameraInfo.from(ci).getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            float v = d == null ? 0 : d; // dioptres: bigger = closer focus
            if (v > bestD) { bestD = v; best = ci; }
        }
        return new Lens("macro", Camera2CameraInfo.from(best).getCameraId(), Math.max(1f, Math.min(2f, maxZoom(best))));
    }

    // ---------------- lenses ----------------

    /** 35 mm-equivalent focal length of a camera, used to tell ultra-wide / main / telephoto apart. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static float equivFocal(CameraInfo ci) {
        Camera2CameraInfo c = Camera2CameraInfo.from(ci);
        float[] f = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        android.util.SizeF s = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (f == null || f.length == 0 || s == null) return 0;
        double diag = Math.hypot(s.getWidth(), s.getHeight());
        return (float) (f[0] * 43.27 / diag);
    }

    private static float maxZoom(CameraInfo ci) {
        return ci.getZoomState().getValue() != null ? ci.getZoomState().getValue().getMaxZoomRatio() : 1f;
    }

    private static float minZoom(CameraInfo ci) {
        return ci.getZoomState().getValue() != null ? ci.getZoomState().getValue().getMinZoomRatio() : 1f;
    }

    private static String fmt(float z) {
        return (Math.abs(z - Math.round(z)) < 0.05f ? String.valueOf(Math.round(z)) : String.format(Locale.US, "%.1f", z)) + "x";
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void buildLenses(List<CameraInfo> infos) {
        lenses.clear();
        if (front) {
            // Selfie camera: the full sensor is the wide view; Samsung's normal selfie is cropped ~1.25x.
            CameraInfo ci = infos.get(0);
            String id = Camera2CameraInfo.from(ci).getCameraId();
            if (maxZoom(ci) >= 1.25f) {
                lenses.add(new Lens("0.8x", id, 1f));
                lenses.add(new Lens("1x", id, 1.25f));
            } else {
                lenses.add(new Lens("1x", id, 1f));
            }
            return;
        }
        // Main camera = the back camera closest to a normal ~24 mm view.
        CameraInfo main = infos.get(0);
        float mainF = equivFocal(main);
        for (CameraInfo ci : infos) {
            float f = equivFocal(ci);
            if (f > 0 && (mainF <= 0 || Math.abs(f - 24) < Math.abs(mainF - 24))) { main = ci; mainF = f; }
        }
        // If the phone gives one combined camera that zooms below 1x (it switches lenses itself), use zoom steps.
        CameraInfo multi = null;
        for (CameraInfo ci : infos) if (minZoom(ci) < 0.95f) { multi = ci; break; }
        if (multi != null) {
            String id = Camera2CameraInfo.from(multi).getCameraId();
            lenses.add(new Lens(fmt(minZoom(multi)), id, minZoom(multi)));
            lenses.add(new Lens("1x", id, 1f));
            if (maxZoom(multi) >= 2.9f) lenses.add(new Lens("3x", id, 3f));
            // A separate telephoto the combined camera can't reach.
            if (maxZoom(multi) < 2.9f) addSeparate(infos, mainF, 1.8f, 99f);
            return;
        }
        addSeparate(infos, mainF, 0f, 0.8f);                                         // ultra-wide
        lenses.add(new Lens("1x", Camera2CameraInfo.from(main).getCameraId(), 1f)); // main
        addSeparate(infos, mainF, 1.8f, 99f);                                        // telephoto
        if (lenses.size() == 1 && maxZoom(main) >= 3f) lenses.add(new Lens("3x", Camera2CameraInfo.from(main).getCameraId(), 3f));
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void addSeparate(List<CameraInfo> infos, float mainF, float lo, float hi) {
        if (mainF <= 0) return;
        for (CameraInfo ci : infos) {
            float r = equivFocal(ci) / mainF;
            if (r > lo && r < hi) {
                lenses.add(new Lens(fmt(r), Camera2CameraInfo.from(ci).getCameraId(), 1f));
                return;
            }
        }
    }

    private int defaultLens() {
        for (int i = 0; i < lenses.size(); i++) if (lenses.get(i).label.equals("1x")) return i;
        return 0;
    }

    private void showLenses() {
        lensRow.removeAllViews();
        float d = getResources().getDisplayMetrics().density;
        for (int i = 0; i < lenses.size(); i++) {
            final int k = i;
            TextView t = new TextView(this);
            t.setText(lenses.get(i).label);
            t.setGravity(android.view.Gravity.CENTER);
            t.setTextSize(12);
            t.setTypeface(null, android.graphics.Typeface.BOLD);
            t.setBackgroundResource(R.drawable.lens_btn);
            t.setTextColor(i == lensIdx ? 0xFFFFC107 : 0xFFFFFFFF);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) (42 * d), (int) (42 * d));
            lp.setMargins((int) (6 * d), 0, (int) (6 * d), 0);
            t.setLayoutParams(lp);
            t.setOnClickListener(v -> {
                if (recording != null || k == lensIdx) return;
                Lens now = lenses.get(lensIdx), next = lenses.get(k);
                prefs.edit().putInt(front ? "lensF" : "lensB", k).apply();
                if (next.cameraId.equals(now.cameraId) && camera != null) {
                    lensIdx = k;
                    camera.getCameraControl().setZoomRatio(next.zoom);
                    showLenses();
                } else {
                    bindCamera();
                }
            });
            lensRow.addView(t);
        }
        lensRow.setVisibility(lenses.size() > 1 ? View.VISIBLE : View.GONE);
    }

    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static <T> void rawish(Camera2Interop.Extender<T> e, CameraCharacteristicsHelper ch, boolean denoise) {
        if (ch.has(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CaptureRequest.EDGE_MODE_OFF)) {
            e.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
        }
        int want = denoise ? CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY : CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL;
        int nr = ch.has(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, want)
                ? want : CaptureRequest.NOISE_REDUCTION_MODE_FAST;
        e.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, nr);
        e.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED);
        e.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
    }

    /** Video camera settings: no sharpening (the look does it), clean noise, optional 24 fps. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void applyVideoLook() {
        if (camera == null || ch == null) return;
        Camera2CameraControl cc = Camera2CameraControl.from(camera.getCameraControl());
        if (!videoMode) {
            cc.clearCaptureRequestOptions();
            return;
        }
        CaptureRequestOptions.Builder o = new CaptureRequestOptions.Builder();
        o.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED);
        if (ch.has(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CaptureRequest.EDGE_MODE_OFF)) {
            o.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
        }
        // Colours stay the phone's own natural ones; only sharpening is off (soft) and noise is cleaned well.
        int nr = prefs.getBoolean("denoise", true) ? CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY : CaptureRequest.NOISE_REDUCTION_MODE_FAST;
        if (ch.has(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, nr)) {
            o.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, nr);
        }
        if (prefs.getBoolean("stab", true)) {
            if (stabMode != -1) {
                o.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stabMode);
            } else if (ch.has(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                o.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
            }
        }
        if (prefs.getBoolean("fps24", true)) {
            Range<Integer>[] ranges = ch.info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges != null) for (Range<Integer> r : ranges) {
                if (r.getLower() == 24 && r.getUpper() == 24) {
                    o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r);
                    break;
                }
            }
        }
        cc.setCaptureRequestOptions(o.build());
    }

    private void setMode(boolean video) {
        if (recording != null || video == videoMode) return;
        videoMode = video;
        stabTry = 0;
        prefs.edit().putBoolean("video", video).apply();
        showMode();
        bindCamera();
    }

    private void setKind(int k) {
        if (recording != null || (!videoMode && k == kind)) return;
        kind = k;
        videoMode = false;
        prefs.edit().putBoolean("video", false).putInt("kind", k).apply();
        showMode();
        bindCamera();
    }

    private void showMode() {
        int on = 0xFFFFC107, off = 0x99FFFFFF;
        modePhoto.setTextColor(!videoMode && kind == KIND_PHOTO ? on : off);
        modePortrait.setTextColor(!videoMode && kind == KIND_PORTRAIT ? on : off);
        modeMacro.setTextColor(!videoMode && kind == KIND_MACRO ? on : off);
        modeNight.setTextColor(!videoMode && kind == KIND_NIGHT ? on : off);
        modeVideo.setTextColor(videoMode ? on : off);
        shutter.setBackgroundResource(videoMode ? R.drawable.shutter_video : R.drawable.shutter);
    }

    private void toggleRecord() {
        if (recording != null) {
            recording.stop();
            recording = null;
            return;
        }
        if (videoCap == null) return;
        String name = "LOOKS_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, name + ".mp4");
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Looks Camera");
        MediaStoreOutputOptions out = new MediaStoreOutputOptions.Builder(getContentResolver(),
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI).setContentValues(v).build();
        PendingRecording pr;
        android.os.ParcelFileDescriptor pfd = null;
        if (MediaStore.ACTION_VIDEO_CAPTURE.equals(captureAction) && captureOut != null) {
            try {
                pfd = getContentResolver().openFileDescriptor(captureOut, "rw");
            } catch (Exception ignored) {}
        }
        if (pfd != null) {
            pr = videoCap.getOutput().prepareRecording(this, new FileDescriptorOutputOptions.Builder(pfd).build());
        } else {
            pr = videoCap.getOutput().prepareRecording(this, out);
        }
        final android.os.ParcelFileDescriptor fpfd = pfd;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pr = withAudio(pr);
        }
        recording = pr.start(getMainExecutor(), ev -> {
            if (ev instanceof VideoRecordEvent.Start) {
                shutter.setBackgroundResource(R.drawable.shutter_stop);
                recTime.setText("00:00");
                recTime.setVisibility(View.VISIBLE);
            } else if (ev instanceof VideoRecordEvent.Status) {
                long sec = ev.getRecordingStats().getRecordedDurationNanos() / 1_000_000_000L;
                recTime.setText(String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60));
            } else if (ev instanceof VideoRecordEvent.Finalize) {
                VideoRecordEvent.Finalize f = (VideoRecordEvent.Finalize) ev;
                recording = null;
                recTime.setVisibility(View.GONE);
                showMode();
                if (fpfd != null) try { fpfd.close(); } catch (Exception ignored) {}
                Uri uri = fpfd != null ? captureOut : f.getOutputResults().getOutputUri();
                if (captureAction != null && uri != null && !Uri.EMPTY.equals(uri)) {
                    setResult(RESULT_OK, new Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                    finish();
                    return;
                }
                if (uri == null || Uri.EMPTY.equals(uri)) {
                    toast("Video failed to save (error " + f.getError() + ").");
                    return;
                }
                lastPhoto = uri;
                worker.execute(() -> {
                    try {
                        Bitmap th = getContentResolver().loadThumbnail(uri, new Size(160, 160), null);
                        ui.post(() -> thumb.setImageBitmap(th));
                    } catch (Exception ignored) {}
                });
            }
        });
    }

    @android.annotation.SuppressLint("MissingPermission")
    private static PendingRecording withAudio(PendingRecording pr) {
        return pr.withAudioEnabled();
    }

    /** Reads which processing modes this camera allows. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static final class CameraCharacteristicsHelper {
        final Camera2CameraInfo info;

        CameraCharacteristicsHelper(Camera2CameraInfo info) {
            this.info = info;
        }

        boolean has(CameraCharacteristics.Key<int[]> key, int mode) {
            int[] modes = info.getCameraCharacteristic(key);
            if (modes == null) return false;
            for (int m : modes) if (m == mode) return true;
            return false;
        }
    }

    private float evSetting() {
        return prefs.getFloat("ev", -0.7f);
    }

    private void applyEv() {
        float ev = evSetting();
        evBtn.setText(String.format(Locale.US, "%+.1f EV", ev).replace("+0.0", "0.0"));
        if (camera == null) return;
        Range<Integer> range = camera.getCameraInfo().getExposureState().getExposureCompensationRange();
        Rational step = camera.getCameraInfo().getExposureState().getExposureCompensationStep();
        if (step == null || step.floatValue() == 0) return;
        int idx = Math.round(ev / step.floatValue());
        idx = Math.max(range.getLower(), Math.min(range.getUpper(), idx));
        camera.getCameraControl().setExposureCompensationIndex(idx);
    }

    private void cycleFlash() {
        flashMode = flashMode == ImageCapture.FLASH_MODE_OFF ? ImageCapture.FLASH_MODE_AUTO
                : flashMode == ImageCapture.FLASH_MODE_AUTO ? ImageCapture.FLASH_MODE_ON : ImageCapture.FLASH_MODE_OFF;
        flashBtn.setText(flashMode == ImageCapture.FLASH_MODE_OFF ? "FLASH OFF"
                : flashMode == ImageCapture.FLASH_MODE_AUTO ? "FLASH AUTO" : "FLASH ON");
        if (capture != null) capture.setFlashMode(flashMode);
        if (videoMode && camera != null) camera.getCameraControl().enableTorch(flashMode == ImageCapture.FLASH_MODE_ON);
    }

    private void setupGestures() {
        ScaleGestureDetector pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(@NonNull ScaleGestureDetector d) {
                if (camera == null || camera.getCameraInfo().getZoomState().getValue() == null) return false;
                float z = camera.getCameraInfo().getZoomState().getValue().getZoomRatio() * d.getScaleFactor();
                camera.getCameraControl().setZoomRatio(z);
                return true;
            }
        });
        preview.setOnTouchListener((v, e) -> {
            pinch.onTouchEvent(e);
            if (e.getAction() == MotionEvent.ACTION_UP && !pinch.isInProgress() && e.getPointerCount() == 1 && camera != null) {
                MeteringPoint pt = preview.getMeteringPointFactory().createPoint(e.getX(), e.getY());
                camera.getCameraControl().startFocusAndMetering(new FocusMeteringAction.Builder(pt).build());
                v.performClick();
            }
            return true;
        });
    }

    // ---------------- looks ----------------

    private void buildLookChips() {
        looksRow.removeAllViews();
        for (Look l : Look.PRESETS) {
            TextView t = (TextView) getLayoutInflater().inflate(R.layout.chip, looksRow, false);
            t.setText(l.name);
            boolean on = l.id.equals(look.id);
            t.setBackgroundResource(on ? R.drawable.chip_on : R.drawable.chip_off);
            t.setTextColor(on ? 0xFF000000 : 0xFFFFFFFF);
            t.setOnClickListener(v -> {
                if (l.id.equals(look.id)) {
                    toggleStrength();
                    return;
                }
                strengthBox.setVisibility(View.GONE);
                look = Look.load(prefs, l.id);
                prefs.edit().putString("look", l.id).apply();
                buildLookChips();
                applyPreviewLook();
            });
            looksRow.addView(t);
        }
    }

    /** Pop-up to make the selected look stronger or weaker. */
    private void toggleStrength() {
        if (strengthBox.getVisibility() == View.VISIBLE) {
            strengthBox.setVisibility(View.GONE);
            return;
        }
        strengthBar.setOnSeekBarChangeListener(null);
        strengthBar.setMax(200);
        strengthBar.setProgress(look.strength);
        strengthLabel.setText(look.name + "   " + look.strength + "%");
        strengthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean user) {
                look.strength = p;
                strengthLabel.setText(look.name + "   " + p + "%");
                applyPreviewLook();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) { look.save(prefs); }
        });
        strengthBox.setVisibility(View.VISIBLE);
    }

    /** Shows the current look live in the viewfinder (and on video). */
    private void applyPreviewLook() {
        applyVideoLook();
        Look eff = look.effective();
        gl.setLook(eff);
        TextureView tv = findTexture(preview);
        if (tv == null) return;
        if (effectActive || videoMode) {
            tv.setLayerType(View.LAYER_TYPE_NONE, null);
            return;
        }
        // Fallback if the graphics chip path isn't available: colours only.
        Paint p = new Paint();
        p.setColorFilter(new ColorMatrixColorFilter(Processor.previewMatrix(eff)));
        tv.setLayerType(View.LAYER_TYPE_HARDWARE, p);
    }

    private static TextureView findTexture(View v) {
        if (v instanceof TextureView) return (TextureView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextureView t = findTexture(g.getChildAt(i));
                if (t != null) return t;
            }
        }
        return null;
    }

    private void openPanel() {
        ((TextView) findViewById(R.id.panelTitle)).setText(look.name);
        ((TextView) findViewById(R.id.panelAbout)).setText(look.about + " Changes are saved for this look.");
        sliders.removeAllViews();
        for (int i = 0; i < Look.KEYS.length; i++) {
            final int k = i;
            TextView label = (TextView) getLayoutInflater().inflate(R.layout.slider_label, sliders, false);
            SeekBar bar = (SeekBar) getLayoutInflater().inflate(R.layout.slider, sliders, false);
            int min = Look.MIN[k];
            bar.setMax(100 - min);
            bar.setProgress(look.v[k] - min);
            label.setText(Look.LABELS[k] + "   " + look.v[k]);
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                    look.v[k] = p + min;
                    label.setText(Look.LABELS[k] + "   " + look.v[k]);
                    applyPreviewLook();
                }
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) { look.save(prefs); }
            });
            sliders.addView(label);
            sliders.addView(bar);
        }

        // Capture brightness (EV), -2.0 .. +1.0 in 0.1 steps.
        TextView evLabel = findViewById(R.id.evLabel);
        SeekBar evBar = findViewById(R.id.evBar);
        evBar.setMax(30);
        evBar.setProgress(Math.round((evSetting() + 2f) * 10));
        evLabel.setText(String.format(Locale.US, "Camera exposure   %+.1f EV", evSetting()));
        evBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                float ev = p / 10f - 2f;
                prefs.edit().putFloat("ev", ev).apply();
                evLabel.setText(String.format(Locale.US, "Camera exposure   %+.1f EV", ev));
                applyEv();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        Switch wide = findViewById(R.id.wide);
        wide.setChecked(prefs.getBoolean("wide", false));
        wide.setOnCheckedChangeListener((s, on) -> {
            prefs.edit().putBoolean("wide", on).apply();
            updateBars();
        });
        Switch fps = findViewById(R.id.fps24);
        fps.setChecked(prefs.getBoolean("fps24", true));
        fps.setOnCheckedChangeListener((sw, on) -> {
            prefs.edit().putBoolean("fps24", on).apply();
            applyVideoLook();
        });
        Switch dn = findViewById(R.id.denoise);
        dn.setChecked(prefs.getBoolean("denoise", true));
        dn.setOnCheckedChangeListener((sw, on) -> {
            prefs.edit().putBoolean("denoise", on).apply();
            gl.setDenoise(on);
            if (recording == null) bindCamera();
        });
        Switch mir = findViewById(R.id.mirror);
        mir.setChecked(prefs.getBoolean("mirror", true));
        mir.setOnCheckedChangeListener((sw, on) -> {
            prefs.edit().putBoolean("mirror", on).apply();
            if (videoMode && front && recording == null) bindCamera();
        });
        Switch stab = findViewById(R.id.stab);
        stab.setChecked(prefs.getBoolean("stab", true));
        stab.setText(stabSupported || !videoMode ? "Stabilize video" : "Stabilize video (this lens doesn't support it)");
        stab.setOnCheckedChangeListener((sw, on) -> {
            prefs.edit().putBoolean("stab", on).apply();
            stabTry = 0;
            if (videoMode && recording == null) bindCamera();
        });
        Switch orig = findViewById(R.id.original);
        orig.setChecked(prefs.getBoolean("original", false));
        orig.setOnCheckedChangeListener((s, on) -> prefs.edit().putBoolean("original", on).apply());

        panel.setVisibility(View.VISIBLE);
    }

    /** Guide bars showing the 2.39:1 crop when the phone is held sideways. */
    private void updateBars() {
        boolean on = prefs.getBoolean("wide", false);
        int h = frame.getHeight(), w = frame.getWidth();
        if (!on || h == 0) {
            barTop.setVisibility(View.GONE);
            barBottom.setVisibility(View.GONE);
            return;
        }
        // Held sideways, the long side of the 4:3 frame is the height on screen.
        int keep = Math.round(h / WIDE);
        int side = Math.max(0, (w - keep) / 2);
        // Bars on left and right in portrait view (they are top/bottom when the phone is turned).
        android.widget.FrameLayout.LayoutParams la = new android.widget.FrameLayout.LayoutParams(side, ViewGroup.LayoutParams.MATCH_PARENT, android.view.Gravity.START);
        android.widget.FrameLayout.LayoutParams lc = new android.widget.FrameLayout.LayoutParams(side, ViewGroup.LayoutParams.MATCH_PARENT, android.view.Gravity.END);
        barTop.setLayoutParams(la);
        barBottom.setLayoutParams(lc);
        barTop.setVisibility(View.VISIBLE);
        barBottom.setVisibility(View.VISIBLE);
    }

    // ---------------- capture ----------------

    private void takePhoto() {
        if (capture == null) return;
        shutter.setEnabled(false);
        flashOverlay.setAlpha(0.8f);
        flashOverlay.animate().alpha(0f).setDuration(220).start();
        final Look using = look.effective();
        final boolean mirror = front && prefs.getBoolean("mirror", true);
        final String forApp = captureAction;
        final Uri appOut = captureOut;
        final boolean wide = prefs.getBoolean("wide", false);
        final boolean keepOriginal = prefs.getBoolean("original", false);
        final boolean denoise = prefs.getBoolean("denoise", true);
        final boolean portrait = kind == KIND_PORTRAIT;
        final boolean phoneBlur = bokehActive;
        capture.takePicture(worker, new ImageCapture.OnImageCapturedCallback() {
            @Override
            public void onCaptureSuccess(@NonNull ImageProxy image) {
                ui.post(() -> {
                    busy.setVisibility(View.VISIBLE);
                    if (!phoneBlur) shutter.setEnabled(true);
                });
                try {
                    final int rot = image.getImageInfo().getRotationDegrees();
                    final byte[] jpeg = bytes(image);
                    if (phoneBlur) {
                        // The moment is captured. Now a quick plain shot, used only for its colours.
                        ui.post(() -> shootReference(mirror, ref -> develop(jpeg, rot, ref)));
                    } else {
                        develop(jpeg, rot, null);
                    }
                } catch (Throwable t) {
                    failed(t);
                }
            }

            private void failed(Throwable t) {
                ui.post(() -> {
                    shutter.setEnabled(true);
                    busy.setVisibility(View.GONE);
                    toast("Couldn't save the photo: " + t.getMessage());
                });
            }

            private void develop(byte[] jpeg, int rot, Engine.Img ref) {
                try {
                    Bitmap bmp = decode(jpeg);
                    bmp = orient(bmp, rot, mirror);
                    String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                    Engine.Img img;
                    if (ref != null) {
                        img = Processor.pixels(bmp);
                        if (Engine.matchColours(img, ref)) {
                            bmp.recycle();
                            bmp = Processor.bitmap(img);
                        }
                        img = null;
                    }
                    if (wide && bmp.getWidth() > bmp.getHeight()) bmp = cropWide(bmp);
                    if (keepOriginal && forApp == null) save(bmp, "LOOKS_" + stamp + "_original");
                    img = Processor.pixels(bmp);
                    if (portrait && !phoneBlur) blurBackground(bmp, img);
                    bmp.recycle();
                    // The phone's portrait shot is already cleaned of noise; cleaning it again would smear skin.
                    Bitmap done = Processor.apply(img, using, denoise && !phoneBlur);
                    if (forApp != null) {
                        returnPhoto(done, appOut);
                        return;
                    }
                    Uri uri = save(done, "LOOKS_" + stamp + (!portrait ? "" : phoneBlur ? "_phone_portrait" : "_app_portrait"));
                    Bitmap small = Bitmap.createScaledBitmap(done, 160, Math.max(1, 160 * done.getHeight() / done.getWidth()), true);
                    done.recycle();
                    ui.post(() -> {
                        lastPhoto = uri;
                        thumb.setImageBitmap(small);
                        busy.setVisibility(View.GONE);
                    });
                } catch (Throwable t) {
                    failed(t);
                }
            }

            @Override
            public void onError(@NonNull ImageCaptureException e) {
                ui.post(() -> {
                    shutter.setEnabled(true);
                    if (phoneBlur && bokehActive) {
                        bokehFailed = true; // this phone's portrait mode doesn't work for apps: use our own blur
                        bindCamera();
                    }
                    toast("Capture failed: " + e.getMessage());
                });
            }
        });
    }

    private static byte[] bytes(ImageProxy image) {
        try {
            ByteBuffer buf = image.getPlanes()[0].getBuffer();
            byte[] jpeg = new byte[buf.remaining()];
            buf.get(jpeg);
            return jpeg;
        } finally {
            image.close();
        }
    }

    /**
     * Takes a plain photo through the app's normal camera settings right after a phone-portrait shot, then puts
     * the portrait camera back. {@code then} runs on the worker thread, with null if the shot didn't work out.
     */
    private void shootReference(boolean mirror, Consumer<Engine.Img> then) {
        if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) {
            shutter.setEnabled(true);
            worker.execute(() -> then.accept(null));
            return;
        }
        bindCamera(true);
        final ImageCapture c = capture;
        final AtomicBoolean finished = new AtomicBoolean();
        final Consumer<Engine.Img> finish = ref -> {
            if (!finished.compareAndSet(false, true)) return;
            ui.post(() -> {
                shutter.setEnabled(true);
                if (capture == c && !isDestroyed()) bindCamera(); // unless the mode was changed meanwhile
            });
            worker.execute(() -> then.accept(ref));
        };
        if (c == null) {
            finish.accept(null);
            return;
        }
        // Give exposure and white balance a moment to settle after the switch.
        ui.postDelayed(() -> {
            try {
                c.takePicture(worker, new ImageCapture.OnImageCapturedCallback() {
                    @Override
                    public void onCaptureSuccess(@NonNull ImageProxy image) {
                        Engine.Img ref = null;
                        try {
                            int rot = image.getImageInfo().getRotationDegrees();
                            Bitmap b = orient(decode(bytes(image)), rot, mirror);
                            ref = Processor.pixels(b);
                            b.recycle();
                        } catch (Throwable ignored) {}
                        finish.accept(ref);
                    }

                    @Override
                    public void onError(@NonNull ImageCaptureException e) {
                        finish.accept(null);
                    }
                });
            } catch (Exception e) {
                finish.accept(null);
            }
        }, 700);
        ui.postDelayed(() -> finish.accept(null), 6000);
    }

    private static Bitmap decode(byte[] jpeg) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > 4600) sample *= 2; // keep memory sane on 50/200 MP sensors
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        o.inMutable = false;
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
    }

    private static Bitmap orient(Bitmap b, int degrees, boolean mirror) {
        if (degrees == 0 && !mirror) return b;
        Matrix m = new Matrix();
        m.postRotate(degrees);
        if (mirror) m.postScale(-1, 1);
        Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        if (r != b) b.recycle();
        return r;
    }

    private static Bitmap shrink(Bitmap b, int longSide) {
        int w = b.getWidth(), h = b.getHeight(), m = Math.max(w, h);
        if (m <= longSide) return b;
        Bitmap r = Bitmap.createScaledBitmap(b, w * longSide / m, h * longSide / m, true);
        if (r != b) b.recycle();
        return r;
    }

    /**
     * Portrait mode: finds the person (on the phone, no internet) and blurs everything behind them like a
     * big-aperture lens. If nobody is found the photo is left sharp.
     */
    private static void blurBackground(Bitmap bmp, Engine.Img img) {
        try {
            int w = bmp.getWidth(), h = bmp.getHeight();
            float s = Math.min(1f, 1280f / Math.max(w, h));
            Bitmap small = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)), true);
            int mw = small.getWidth(), mh = small.getHeight();
            float[] conf = subjectMask(small);
            if (conf == null) {
                // Backup: the older, built-in person detector (lower detail).
                int[] size = new int[2];
                conf = selfieMask(small, size);
                if (conf != null) { mw = size[0]; mh = size[1]; }
            }
            if (small != bmp) small.recycle();
            if (conf != null) Engine.portrait(img, conf, mw, mh, 1f);
        } catch (Throwable ignored) {
            // Leave the photo sharp rather than failing the shot.
        }
    }

    /** Google's detailed subject cut-out (Play services). Mask is the same size as the input. */
    private static float[] subjectMask(Bitmap small) {
        SubjectSegmenter seg = null;
        try {
            seg = SubjectSegmentation.getClient(new SubjectSegmenterOptions.Builder()
                    .enableForegroundConfidenceMask().build());
            SubjectSegmentationResult r = Tasks.await(seg.process(InputImage.fromBitmap(small, 0)));
            java.nio.FloatBuffer fb = r.getForegroundConfidenceMask();
            if (fb == null) return null;
            fb.rewind();
            float[] conf = new float[small.getWidth() * small.getHeight()];
            fb.get(conf);
            return conf;
        } catch (Throwable e) {
            return null;
        } finally {
            if (seg != null) seg.close();
        }
    }

    private static float[] selfieMask(Bitmap small, int[] size) {
        Segmenter seg = null;
        try {
            seg = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build());
            SegmentationMask mask = Tasks.await(seg.process(InputImage.fromBitmap(small, 0)));
            size[0] = mask.getWidth();
            size[1] = mask.getHeight();
            java.nio.ByteBuffer buf = mask.getBuffer();
            buf.rewind();
            buf.order(java.nio.ByteOrder.nativeOrder());
            float[] conf = new float[size[0] * size[1]];
            for (int i = 0; i < conf.length; i++) conf[i] = buf.getFloat();
            return conf;
        } catch (Throwable e) {
            return null;
        } finally {
            if (seg != null) seg.close();
        }
    }

    /** Another app asked for a photo: hand it back and close. */
    private void returnPhoto(Bitmap done, Uri out) throws Exception {
        Intent data = new Intent();
        if (out != null) {
            try (OutputStream o = getContentResolver().openOutputStream(out)) {
                if (o == null || !done.compress(Bitmap.CompressFormat.JPEG, 95, o)) throw new Exception("write failed");
            }
            done.recycle();
        } else {
            Bitmap small = shrink(done, 640);
            data.putExtra("data", small);
        }
        ui.post(() -> {
            setResult(RESULT_OK, data);
            finish();
        });
    }

    private static Bitmap cropWide(Bitmap b) {
        int h = Math.round(b.getWidth() / WIDE);
        if (h >= b.getHeight()) return b;
        Bitmap c = Bitmap.createBitmap(b, 0, (b.getHeight() - h) / 2, b.getWidth(), h);
        if (c != b) b.recycle();
        return c;
    }

    private Uri save(Bitmap bmp, String name) throws Exception {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, name + ".jpg");
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Looks Camera");
        v.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("no storage");
        try (OutputStream o = getContentResolver().openOutputStream(uri)) {
            if (o == null || !bmp.compress(Bitmap.CompressFormat.JPEG, 95, o)) throw new Exception("write failed");
        }
        v.clear();
        v.put(MediaStore.Images.Media.IS_PENDING, 0);
        getContentResolver().update(uri, v, null, null);
        return uri;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (recording != null) {
            recording.stop();
            recording = null;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdown();
        if (gl != null) gl.release();
    }
}
