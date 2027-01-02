// Some texts follow Android (Apache-2.0), see NOTICE
package tinydroid;

import android.app.Activity;
import android.content.*;
import android.graphics.*;
import android.hardware.*;
import android.hardware.camera2.*;
import android.hardware.camera2.impl.*;
import android.hardware.camera2.params.*;
import android.hardware.camera2.utils.SubmitInfo;
import android.graphics.ImageFormat;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

import static tinydroid.Sys.tr;

/**
 * The computer's webcam (Tahap 4b), in the two ways apps ask for a camera:
 * the photo intent, which needs no permission and shows this screen, and
 * Camera2, one front camera with no flash and no autofocus worth the name.
 * The frames themselves come from the host through core/src/fw/cam.rs; the
 * camera is open only while this screen is up or a Camera2 device is
 * connected, and the indicator dots say so. Nothing is kept but the photo
 * the user takes.
 */
public final class Cam extends Activity {
    // the door into core/src/fw/cam.rs
    static native boolean has();
    static native int state();
    static native long seq();
    static native long stamp();
    static native int[] size();
    static native void start(int owner);
    static native void stop(int owner);
    static native int attach(Surface s, int w, int h, int fmt, boolean once);
    static native void detach(int id);
    static native byte[] jpeg(int quality);
    static native String legacyParams();

    private static final int OWNER_PHOTO = 1, OWNER_DEVICE = 2;
    private SurfaceView view;
    private TextView status;
    private Button take;
    private int consumer;
    private final Handler h = new Handler(Boot.looper);
    private boolean done;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setResult(RESULT_CANCELED);
        if (!has()) { Store.toast(tr("This device has no camera")); finish(); return; }
        float d = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff101010);
        getWindow().setStatusBarColor(0xff101010);
        view = new SurfaceView(this);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        status = new TextView(this);
        status.setText(tr("Starting the camera…"));
        status.setTextColor(0xffcccccc);
        status.setTextSize(14);
        status.setPadding((int) (16 * d), (int) (8 * d), (int) (16 * d), 0);
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout foot = new LinearLayout(this);
        foot.setPadding((int) (16 * d), (int) (8 * d), (int) (16 * d), (int) (16 * d));
        Button cancel = new Button(this);
        cancel.setText(tr("Cancel"));
        cancel.setOnClickListener(v -> finish());
        foot.addView(cancel, new LinearLayout.LayoutParams(0, -2, 1));
        take = new Button(this);
        take.setText(tr("Take photo"));
        take.setEnabled(false);
        take.setOnClickListener(v -> take());
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1);
        p.setMarginStart((int) (12 * d));
        foot.addView(take, p);
        root.addView(foot, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        view.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder holder) {
                if (consumer == 0) consumer = attach(holder.getSurface(), 0, 0, 0x22, false);
            }
            public void surfaceChanged(SurfaceHolder holder, int f, int w, int hh) { }
            public void surfaceDestroyed(SurfaceHolder holder) {
                if (consumer != 0) { detach(consumer); consumer = 0; }
            }
        });
        start(OWNER_PHOTO);
        h.postDelayed(this::look, 200);
    }

    /** Until frames come the button stays off; if none can come, say so and go. */
    private void look() {
        if (done || isFinishing()) return;
        int s = state();
        if (s < 0) {
            Store.toast(tr("The camera could not be opened"));
            finish();
            return;
        }
        if (s > 0) {
            int[] z = size();
            status.setText(tr("Camera {0}×{1}", z[0], z[1]));
            take.setEnabled(true);
            return;
        }
        h.postDelayed(this::look, 200);
    }

    @Override protected void onDestroy() {
        done = true;
        if (consumer != 0) { detach(consumer); consumer = 0; }
        stop(OWNER_PHOTO);
        super.onDestroy();
    }

    private void take() {
        byte[] jpg = jpeg(90);
        if (jpg == null) { Store.toast(tr("The camera could not be opened")); return; }
        Intent in = getIntent();
        Uri out = in.getParcelableExtra(MediaStore.EXTRA_OUTPUT);
        try {
            if (out != null) {
                try (OutputStream o = getContentResolver().openOutputStream(out)) {
                    if (o == null) throw new IOException("no stream");
                    o.write(jpg);
                }
                setResult(RESULT_OK, new Intent().setData(out).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
            } else {
                String name = "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera");
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IOException("no row");
                try (OutputStream o = getContentResolver().openOutputStream(uri)) {
                    if (o == null) throw new IOException("no stream");
                    o.write(jpg);
                }
                Intent r = new Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Bitmap full = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
                if (full != null) {
                    int w = Math.min(320, full.getWidth());
                    r.putExtra("data", Bitmap.createScaledBitmap(full, w, Math.max(1, full.getHeight() * w / full.getWidth()), true));
                }
                setResult(RESULT_OK, r);
            }
            finish();
        } catch (IOException | RuntimeException e) {
            android.util.Log.w("tinydroid", "photo", e);
            Store.toast(tr("The photo could not be saved"));
        }
    }

    // ---- Camera2: one front camera, the webcam ----

    private static final int[][] SIZES = { { 960, 540 }, { 854, 480 }, { 640, 480 }, { 320, 240 } };
    // Stream configurations speak HAL pixel formats, not the public
    // ImageFormat ones: JPEG is BLOB (0x21) here, and the framework turns
    // it back into ImageFormat.JPEG for apps. Sending 256 makes it throw
    // "An unknown internal format: 256" and apps fall back to legacy.
    private static final int BLOB = 0x21;
    private static final int[] FORMATS = { ImageFormat.PRIVATE, ImageFormat.YUV_420_888, BLOB };

    // Setting a key also records its name, so the REQUEST_AVAILABLE_*_KEYS
    // lists below are exactly the keys actually set, never a hand-kept
    // copy that can drift. Apps (WhatsApp OneCamera, Discord's
    // Camera2Enumerator) walk those lists and die on a missing one.
    private static <T> void set(CameraMetadataNative m, ArrayList<String> names, CameraCharacteristics.Key<T> k, T v) {
        m.set(k, v); if (names != null) names.add(k.getName());
    }
    private static <T> void set(CameraMetadataNative m, ArrayList<String> names, CaptureRequest.Key<T> k, T v) {
        m.set(k, v); if (names != null) names.add(k.getName());
    }
    private static <T> void set(CameraMetadataNative m, ArrayList<String> names, CaptureResult.Key<T> k, T v) {
        m.set(k, v); if (names != null) names.add(k.getName());
    }
    /** Key names to sorted tags, as the framework expects the lists. */
    private static int[] tags(ArrayList<String> names) {
        LinkedHashSet<String> uniq = new LinkedHashSet<>(names);
        int[] t = new int[uniq.size()];
        int i = 0;
        for (String n : uniq) t[i++] = CameraMetadataNative.getTag(n);
        Arrays.sort(t);
        return t;
    }
    // Session parameters we honour: a subset of the default request keys
    // (filtered against them in characteristics(), so it stays one).
    private static final String[] SESSION_KEYS = {
        "android.control.mode", "android.control.aeMode", "android.control.afMode",
        "android.control.awbMode", "android.control.aeTargetFpsRange",
        "android.control.aeAntibandingMode", "android.control.videoStabilizationMode",
        "android.control.zoomRatio", "android.scaler.cropRegion",
    };

    static CameraMetadataNative characteristics() {
        CameraMetadataNative m = new CameraMetadataNative();
        ArrayList<String> names = new ArrayList<>();
        set(m, names, CameraCharacteristics.LENS_FACING, CameraCharacteristics.LENS_FACING_FRONT);
        set(m, names, CameraCharacteristics.SENSOR_ORIENTATION, 0);
        set(m, names, CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL, CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED);
        set(m, names, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[] { CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE });
        set(m, names, CameraCharacteristics.FLASH_INFO_AVAILABLE, false);
        ArrayList<StreamConfiguration> cfgs = new ArrayList<>();
        ArrayList<StreamConfigurationDuration> mins = new ArrayList<>(), stalls = new ArrayList<>();
        ArrayList<Size> jpegSizes = new ArrayList<>(), procSizes = new ArrayList<>();
        ArrayList<Long> jpegMins = new ArrayList<>(), procMins = new ArrayList<>();
        for (int f : FORMATS) for (int[] s : SIZES) {
            cfgs.add(new StreamConfiguration(f, s[0], s[1], false));
            mins.add(new StreamConfigurationDuration(f, s[0], s[1], 33_333_333L));
            stalls.add(new StreamConfigurationDuration(f, s[0], s[1], f == BLOB ? 100_000_000L : 0L));
            if (f == BLOB) { jpegSizes.add(new Size(s[0], s[1])); jpegMins.add(33_333_333L); }
            if (f == ImageFormat.YUV_420_888) { procSizes.add(new Size(s[0], s[1])); procMins.add(33_333_333L); }
        }
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_STREAM_CONFIGURATIONS, cfgs.toArray(new StreamConfiguration[0]));
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_MIN_FRAME_DURATIONS, mins.toArray(new StreamConfigurationDuration[0]));
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_STALL_DURATIONS, stalls.toArray(new StreamConfigurationDuration[0]));
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_FORMATS, FORMATS.clone());
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_JPEG_SIZES, jpegSizes.toArray(new Size[0]));
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_PROCESSED_SIZES, procSizes.toArray(new Size[0]));
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_JPEG_MIN_DURATIONS, toLongs(jpegMins));
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_PROCESSED_MIN_DURATIONS, toLongs(procMins));
        set(m, names, CameraCharacteristics.SCALER_CROPPING_TYPE, CameraCharacteristics.SCALER_CROPPING_TYPE_CENTER_ONLY);
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, 1.0f);
        set(m, names, CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, new Rect(0, 0, 960, 540));
        set(m, names, CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE, new Size(960, 540));
        set(m, names, CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, new SizeF(4.8f, 2.7f));
        set(m, names, CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE, CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME);
        set(m, names, CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE, new Range<>(100, 800));
        set(m, names, CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE, new Range<>(1_000_000L, 33_333_333L));
        set(m, names, CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION, 33_333_333L);
        set(m, names, CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, new float[] { 4.0f });
        set(m, names, CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES, new float[] { 2.8f });
        set(m, names, CameraCharacteristics.LENS_INFO_AVAILABLE_FILTER_DENSITIES, new float[] { 0.0f });
        set(m, names, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, new int[] { CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_OFF });
        set(m, names, CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE, 0.0f);
        set(m, names, CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE, 0.0f);
        set(m, names, CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION, CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED);
        set(m, names, CameraCharacteristics.CONTROL_AVAILABLE_MODES, new int[] { CameraCharacteristics.CONTROL_MODE_OFF, CameraCharacteristics.CONTROL_MODE_AUTO });
        set(m, names, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES, new int[] { CameraCharacteristics.CONTROL_AE_MODE_ON });
        set(m, names, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, new int[] { CameraCharacteristics.CONTROL_AF_MODE_OFF, CameraCharacteristics.CONTROL_AF_MODE_AUTO });
        set(m, names, CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, new int[] { CameraCharacteristics.CONTROL_AWB_MODE_AUTO });
        set(m, names, CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, new Range[] { new Range<>(15, 30), new Range<>(30, 30) });
        set(m, names, CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, new Range<>(0, 0));
        set(m, names, CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, Rational.ZERO);
        set(m, names, CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE, false);
        set(m, names, CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE, false);
        set(m, names, CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS, new int[] { CameraCharacteristics.CONTROL_EFFECT_MODE_OFF });
        set(m, names, CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES, new int[] { CameraCharacteristics.CONTROL_SCENE_MODE_DISABLED });
        set(m, names, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, new int[] { CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_OFF });
        set(m, names, CameraCharacteristics.CONTROL_MAX_REGIONS, new int[] { 0, 0, 0 });
        set(m, names, CameraCharacteristics.CONTROL_MAX_REGIONS_AE, 0);
        set(m, names, CameraCharacteristics.CONTROL_MAX_REGIONS_AF, 0);
        set(m, names, CameraCharacteristics.CONTROL_MAX_REGIONS_AWB, 0);
        set(m, names, CameraCharacteristics.JPEG_AVAILABLE_THUMBNAIL_SIZES, new Size[] { new Size(0, 0), new Size(320, 240) });
        set(m, names, CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_STREAMS, new int[] { 0, 2, 1 });
        set(m, names, CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC, 2);
        set(m, names, CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC_STALLING, 1);
        set(m, names, CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_RAW, 0);
        set(m, names, CameraCharacteristics.REQUEST_MAX_NUM_INPUT_STREAMS, 0);
        set(m, names, CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH, (byte) 4);
        set(m, names, CameraCharacteristics.REQUEST_PARTIAL_RESULT_COUNT, 1);
        set(m, names, CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES, new int[] { CameraCharacteristics.STATISTICS_FACE_DETECT_MODE_OFF });
        set(m, names, CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT, 0);
        set(m, names, CameraCharacteristics.STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES, new boolean[] { false });
        set(m, names, CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES, new int[] { CameraCharacteristics.STATISTICS_LENS_SHADING_MAP_MODE_OFF });
        set(m, names, CameraCharacteristics.SYNC_MAX_LATENCY, CameraCharacteristics.SYNC_MAX_LATENCY_PER_FRAME_CONTROL);
        set(m, names, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, new int[] { CameraCharacteristics.EDGE_MODE_OFF });
        set(m, names, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, new int[] { CameraCharacteristics.NOISE_REDUCTION_MODE_OFF });
        set(m, names, CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, new int[] { CameraCharacteristics.HOT_PIXEL_MODE_OFF });
        set(m, names, CameraCharacteristics.SHADING_AVAILABLE_MODES, new int[] { CameraCharacteristics.SHADING_MODE_OFF });
        set(m, names, CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES, new int[] { CameraCharacteristics.TONEMAP_MODE_FAST });
        set(m, names, CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS, 0);
        set(m, names, CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, new int[] { CameraCharacteristics.COLOR_CORRECTION_ABERRATION_MODE_OFF });
        // WhatsApp's in-chat camera (OneCamera, Camera2) reads these and
        // dies with an NPE on a null one ("Can't start camera"); a real
        // phone always reports them, so report honest fixed values.
        set(m, names, CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE, new Range<>(1.0f, 1.0f));
        set(m, names, CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, new int[] { CameraCharacteristics.CONTROL_AE_ANTIBANDING_MODE_AUTO });
        set(m, names, CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE, new Range<>(100, 100));
        set(m, names, CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE, new Rect(0, 0, 960, 540));
        set(m, names, CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT, CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB);
        set(m, names, CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL, 1023);
        set(m, names, CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN, new android.hardware.camera2.params.BlackLevelPattern(new int[] { 64, 64, 64, 64 }));
        set(m, names, CameraCharacteristics.SENSOR_OPTICAL_BLACK_REGIONS, new Rect[] { new Rect(0, 0, 0, 0) });
        set(m, names, CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY, 800);
        set(m, names, CameraCharacteristics.LENS_INFO_SHADING_MAP_SIZE, new Size(1, 1));
        set(m, names, CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES, new int[] { CameraCharacteristics.SCALER_ROTATE_AND_CROP_NONE });
        set(m, names, CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES, new int[] { CameraCharacteristics.STATISTICS_OIS_DATA_MODE_OFF });
        set(m, names, CameraCharacteristics.INFO_VERSION, "1.0");
        set(m, names, CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES, new int[] { CameraCharacteristics.DISTORTION_CORRECTION_MODE_OFF });
        // No logical multi-camera: the physical ids are an empty byte
        // string and there are no physical request keys. Apps that ask
        // getPhysicalCameraIds()/getAvailablePhysicalCameraRequestKeys()
        // must hear "none", not meet a missing key.
        set(m, names, CameraCharacteristics.LOGICAL_MULTI_CAMERA_PHYSICAL_IDS, new byte[0]);
        set(m, names, CameraCharacteristics.REQUEST_AVAILABLE_PHYSICAL_CAMERA_REQUEST_KEYS, new int[0]);
        // The available-keys lists: characteristics is exactly the keys
        // set above plus the stream configuration map the framework
        // derives from them; request/result are collected by building a
        // default request and a result the same way apps will see them.
        ArrayList<String> reqNames = new ArrayList<>();
        defaultRequest(CameraDevice.TEMPLATE_PREVIEW, reqNames);
        ArrayList<String> resNames = new ArrayList<>();
        fillResult(new CameraMetadataNative(), 0, 0, resNames);
        ArrayList<String> sessionNames = new ArrayList<>();
        for (String n : SESSION_KEYS) if (reqNames.contains(n)) sessionNames.add(n);
        names.add("android.scaler.streamConfigurationMap");
        names.add(CameraCharacteristics.REQUEST_AVAILABLE_CHARACTERISTICS_KEYS.getName());
        names.add(CameraCharacteristics.REQUEST_AVAILABLE_REQUEST_KEYS.getName());
        names.add(CameraCharacteristics.REQUEST_AVAILABLE_RESULT_KEYS.getName());
        names.add(CameraCharacteristics.REQUEST_AVAILABLE_SESSION_KEYS.getName());
        m.set(CameraCharacteristics.REQUEST_AVAILABLE_CHARACTERISTICS_KEYS, tags(names));
        m.set(CameraCharacteristics.REQUEST_AVAILABLE_REQUEST_KEYS, tags(reqNames));
        m.set(CameraCharacteristics.REQUEST_AVAILABLE_RESULT_KEYS, tags(resNames));
        m.set(CameraCharacteristics.REQUEST_AVAILABLE_SESSION_KEYS, tags(sessionNames));
        return m;
    }
    private static long[] toLongs(ArrayList<Long> l) { long[] r = new long[l.size()]; for (int i = 0; i < r.length; i++) r[i] = l.get(i); return r; }

    static CameraMetadataNative defaultRequest(int template) { return defaultRequest(template, null); }

    private static CameraMetadataNative defaultRequest(int template, ArrayList<String> names) {
        CameraMetadataNative m = new CameraMetadataNative();
        set(m, names, CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        set(m, names, CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        set(m, names, CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        set(m, names, CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
        set(m, names, CaptureRequest.CONTROL_CAPTURE_INTENT, template == CameraDevice.TEMPLATE_STILL_CAPTURE ? CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE
            : template == CameraDevice.TEMPLATE_RECORD ? CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
            : template == CameraDevice.TEMPLATE_VIDEO_SNAPSHOT ? CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_SNAPSHOT
            : template == CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG ? CaptureRequest.CONTROL_CAPTURE_INTENT_ZERO_SHUTTER_LAG
            : CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW);
        set(m, names, CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(15, 30));
        set(m, names, CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF);
        set(m, names, CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED);
        set(m, names, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        set(m, names, CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
        set(m, names, CaptureRequest.JPEG_QUALITY, (byte) 90);
        set(m, names, CaptureRequest.JPEG_ORIENTATION, 0);
        set(m, names, CaptureRequest.SENSOR_EXPOSURE_TIME, 16_666_666L);
        set(m, names, CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L);
        set(m, names, CaptureRequest.SENSOR_SENSITIVITY, 200);
        set(m, names, CaptureRequest.LENS_FOCAL_LENGTH, 4.0f);
        set(m, names, CaptureRequest.LENS_APERTURE, 2.8f);
        set(m, names, CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f);
        set(m, names, CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
        set(m, names, CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF);
        set(m, names, CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF);
        set(m, names, CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_OFF);
        set(m, names, CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST);
        set(m, names, CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF);
        // The rest of what a real phone's default request carries; apps
        // read these back and treat a missing one as a broken camera.
        set(m, names, CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f);
        set(m, names, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO);
        set(m, names, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0);
        set(m, names, CaptureRequest.CONTROL_AE_LOCK, false);
        set(m, names, CaptureRequest.CONTROL_AWB_LOCK, false);
        set(m, names, CaptureRequest.SCALER_CROP_REGION, new Rect(0, 0, 960, 540));
        set(m, names, CaptureRequest.JPEG_THUMBNAIL_QUALITY, (byte) 90);
        set(m, names, CaptureRequest.JPEG_THUMBNAIL_SIZE, new Size(320, 240));
        set(m, names, CaptureRequest.STATISTICS_HOT_PIXEL_MAP_MODE, false);
        set(m, names, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_OFF);
        set(m, names, CaptureRequest.STATISTICS_OIS_DATA_MODE, CaptureRequest.STATISTICS_OIS_DATA_MODE_OFF);
        set(m, names, CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_FAST);
        set(m, names, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF);
        set(m, names, CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_OFF);
        set(m, names, CaptureRequest.BLACK_LEVEL_LOCK, false);
        set(m, names, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        return m;
    }

    /** One frame's result: the default request's modes mirrored back,
     *  plus empty face statistics (no faces, ever) and zero rolling
     *  shutter skew. Also used with a names list to collect exactly the
     *  result keys for REQUEST_AVAILABLE_RESULT_KEYS. */
    private static void fillResult(CameraMetadataNative m, long stamp, long frameNumber, ArrayList<String> names) {
        set(m, names, CaptureResult.SENSOR_TIMESTAMP, stamp);
        set(m, names, CaptureResult.SYNC_FRAME_NUMBER, frameNumber);
        set(m, names, CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW, 0L);
        set(m, names, CaptureResult.CONTROL_MODE, CaptureResult.CONTROL_MODE_AUTO);
        set(m, names, CaptureResult.CONTROL_AE_MODE, CaptureResult.CONTROL_AE_MODE_ON);
        set(m, names, CaptureResult.CONTROL_AE_STATE, CaptureResult.CONTROL_AE_STATE_CONVERGED);
        set(m, names, CaptureResult.CONTROL_AF_MODE, CaptureResult.CONTROL_AF_MODE_AUTO);
        set(m, names, CaptureResult.CONTROL_AF_STATE, CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED);
        set(m, names, CaptureResult.CONTROL_AWB_MODE, CaptureResult.CONTROL_AWB_MODE_AUTO);
        set(m, names, CaptureResult.CONTROL_AWB_STATE, CaptureResult.CONTROL_AWB_STATE_CONVERGED);
        set(m, names, CaptureResult.CONTROL_EFFECT_MODE, CaptureResult.CONTROL_EFFECT_MODE_OFF);
        set(m, names, CaptureResult.CONTROL_SCENE_MODE, CaptureResult.CONTROL_SCENE_MODE_DISABLED);
        set(m, names, CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE, CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        set(m, names, CaptureResult.CONTROL_ZOOM_RATIO, 1.0f);
        set(m, names, CaptureResult.CONTROL_AE_ANTIBANDING_MODE, CaptureResult.CONTROL_AE_ANTIBANDING_MODE_AUTO);
        set(m, names, CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION, 0);
        set(m, names, CaptureResult.CONTROL_AE_LOCK, false);
        set(m, names, CaptureResult.CONTROL_AWB_LOCK, false);
        set(m, names, CaptureResult.SCALER_CROP_REGION, new Rect(0, 0, 960, 540));
        set(m, names, CaptureResult.FLASH_MODE, CaptureResult.FLASH_MODE_OFF);
        set(m, names, CaptureResult.FLASH_STATE, CaptureResult.FLASH_STATE_UNAVAILABLE);
        set(m, names, CaptureResult.LENS_STATE, CaptureResult.LENS_STATE_STATIONARY);
        set(m, names, CaptureResult.LENS_OPTICAL_STABILIZATION_MODE, CaptureResult.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        set(m, names, CaptureResult.SENSOR_EXPOSURE_TIME, 16_666_666L);
        set(m, names, CaptureResult.SENSOR_FRAME_DURATION, 33_333_333L);
        set(m, names, CaptureResult.SENSOR_SENSITIVITY, 200);
        set(m, names, CaptureResult.EDGE_MODE, CaptureResult.EDGE_MODE_OFF);
        set(m, names, CaptureResult.NOISE_REDUCTION_MODE, CaptureResult.NOISE_REDUCTION_MODE_OFF);
        set(m, names, CaptureResult.HOT_PIXEL_MODE, CaptureResult.HOT_PIXEL_MODE_OFF);
        set(m, names, CaptureResult.SHADING_MODE, CaptureResult.SHADING_MODE_OFF);
        set(m, names, CaptureResult.TONEMAP_MODE, CaptureResult.TONEMAP_MODE_FAST);
        set(m, names, CaptureResult.COLOR_CORRECTION_MODE, CaptureResult.COLOR_CORRECTION_MODE_FAST);
        set(m, names, CaptureResult.COLOR_CORRECTION_ABERRATION_MODE, CaptureResult.COLOR_CORRECTION_ABERRATION_MODE_OFF);
        set(m, names, CaptureResult.DISTORTION_CORRECTION_MODE, CaptureResult.DISTORTION_CORRECTION_MODE_OFF);
        set(m, names, CaptureResult.BLACK_LEVEL_LOCK, false);
        set(m, names, CaptureResult.STATISTICS_FACE_DETECT_MODE, CaptureResult.STATISTICS_FACE_DETECT_MODE_OFF);
        set(m, names, CaptureResult.STATISTICS_HOT_PIXEL_MAP_MODE, false);
        set(m, names, CaptureResult.STATISTICS_LENS_SHADING_MAP_MODE, CaptureResult.STATISTICS_LENS_SHADING_MAP_MODE_OFF);
        set(m, names, CaptureResult.STATISTICS_OIS_DATA_MODE, CaptureResult.STATISTICS_OIS_DATA_MODE_OFF);
        set(m, names, CaptureResult.STATISTICS_FACES, new Face[0]);
        set(m, names, CaptureResult.STATISTICS_FACE_IDS, new int[0]);
        set(m, names, CaptureResult.STATISTICS_FACE_SCORES, new byte[0]);
        set(m, names, CaptureResult.STATISTICS_FACE_RECTANGLES, new Rect[0]);
    }

    /** media.camera: what CameraManager talks to. */
    public static abstract class Svc extends ICameraService.Stub {
        final ArrayList<ICameraServiceListener> listeners = new ArrayList<>();
        Dev open;

        public CameraStatus[] addListener(ICameraServiceListener l) {
            if (l != null && !listeners.contains(l)) listeners.add(l);
            if (!has()) return new CameraStatus[0];
            CameraStatus s = new CameraStatus();
            s.cameraId = "0";
            s.status = ICameraServiceListener.STATUS_PRESENT;
            s.unavailablePhysicalCameras = new String[0];
            return new CameraStatus[] { s };
        }
        public void removeListener(ICameraServiceListener l) { listeners.remove(l); }
        public int getNumberOfCameras(int type) { return has() ? 1 : 0; }
        public boolean supportsCameraApi(String id, int version) { return has() && "0".equals(id); }
        public boolean isHiddenPhysicalCamera(String id) { return false; }
        public CameraMetadataNative getCameraCharacteristics(String id) {
            if (!has() || !"0".equals(id)) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "No such camera");
            return characteristics();
        }
        public android.hardware.CameraInfo getCameraInfo(int id) {
            if (!has() || id != 0) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "No such camera");
            android.hardware.CameraInfo i = new android.hardware.CameraInfo();
            i.info = new android.hardware.Camera.CameraInfo();
            i.info.facing = android.hardware.Camera.CameraInfo.CAMERA_FACING_FRONT;
            i.info.orientation = 0;
            return i;
        }
        public String getLegacyParameters(int id) { if (!has() || id != 0) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "No such camera"); return legacyParams(); }
        public ICamera connect(ICameraClient c, int id, String pkg, int uid, int pid) { throw new ServiceSpecificException(ICameraService.ERROR_DEPRECATED_HAL, "No legacy camera"); }
        public ICamera connectLegacy(ICameraClient c, int id, int hal, String pkg, int uid) { throw new ServiceSpecificException(ICameraService.ERROR_DEPRECATED_HAL, "No legacy camera"); }
        public ICameraDeviceUser connectDevice(ICameraDeviceCallbacks cb, String id, String pkg, String attribution, int uid) {
            if (!has() || !"0".equals(id)) throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "No such camera");
            if (!Pm.granted.contains("android.permission.CAMERA")) throw new ServiceSpecificException(ICameraService.ERROR_PERMISSION_DENIED, "No camera permission");
            if (open != null && !open.closed) throw new ServiceSpecificException(ICameraService.ERROR_CAMERA_IN_USE, "Camera in use");
            Dev d = Sys.implement(Dev.class);
            d.svc = this;
            d.cb = cb;
            open = d;
            start(OWNER_DEVICE);
            d.begin();
            for (ICameraServiceListener l : new ArrayList<>(listeners)) try { l.onCameraOpened("0", pkg); } catch (RemoteException e) { }
            return d;
        }
        public void setTorchMode(String id, boolean on, IBinder token) { throw new ServiceSpecificException(ICameraService.ERROR_ILLEGAL_ARGUMENT, "No flash"); }
        public android.hardware.camera2.params.VendorTagDescriptor getCameraVendorTagDescriptor() { return null; }
        public android.hardware.camera2.params.VendorTagDescriptorCache getCameraVendorTagCache() { return null; }
        public android.hardware.camera2.utils.ConcurrentCameraIdCombination[] getConcurrentCameraIds() { return new android.hardware.camera2.utils.ConcurrentCameraIdCombination[0]; }
        public boolean isConcurrentSessionConfigurationSupported(android.hardware.camera2.utils.CameraIdAndSessionConfiguration[] c) { return false; }
        public void notifyDeviceStateChange(long state) { }
        public void notifySystemEvent(int event, int[] args) { }
    }

    /** One connected Camera2 device. Frames go to the surfaces of the
     *  repeating request every frame, and to a single capture's surfaces
     *  once; results follow on this thread's handler. */
    public static abstract class Dev extends ICameraDeviceUser.Stub {
        Svc svc;
        ICameraDeviceCallbacks cb;
        boolean closed, errored;
        final HashMap<Integer, OutputConfiguration> streams = new HashMap<>();
        int nextStream, nextRequest;
        long frameNumber, lastSeq;
        int repeatingId = -1;
        final ArrayList<Integer> repeatingConsumers = new ArrayList<>();
        final ArrayList<int[]> singles = new ArrayList<>(); // request id, consumer id
        final Handler h = new Handler(Boot.looper);

        void begin() { h.postDelayed(this::poll, 16); }

        private void poll() {
            if (closed) return;
            if (state() < 0 && !errored) {
                errored = true;
                try { cb.onDeviceError(ICameraDeviceCallbacks.ERROR_CAMERA_DEVICE, extras(-1, frameNumber)); } catch (RemoteException e) { }
            }
            long s = seq();
            if (s != 0 && s != lastSeq && (repeatingId >= 0 || !singles.isEmpty())) {
                lastSeq = s;
                frameNumber++;
                // one result per request id per frame, however many
                // surfaces that request targeted
                LinkedHashSet<Integer> ids = new LinkedHashSet<>();
                if (repeatingId >= 0) ids.add(repeatingId);
                ArrayList<int[]> done = new ArrayList<>(singles);
                singles.clear();
                for (int[] one : done) ids.add(one[0]);
                for (int id : ids) result(id);
                if (repeatingId < 0 && singles.isEmpty()) try { cb.onDeviceIdle(); } catch (RemoteException e) { }
            }
            h.postDelayed(this::poll, 16);
        }

        private CaptureResultExtras extras(int requestId, long frame) {
            return new CaptureResultExtras(requestId, 0, 0, 0, frame, 1, -1, null, frame, -1, -1);
        }

        private void result(int requestId) {
            CameraMetadataNative m = new CameraMetadataNative();
            fillResult(m, stamp(), frameNumber, null);
            try {
                cb.onCaptureStarted(extras(requestId, frameNumber), stamp());
                // The third argument is the physical cameras' results, an
                // array the framework walks to build the TotalCaptureResult
                // (TotalCaptureResult.<init> iterates it). Null there is a
                // NullPointerException ("Attempt to get length of null
                // array") in every Camera2 app, WhatsApp's in-chat camera
                // first. This camera has no physical cameras under it, so
                // the honest answer is an empty array, never null.
                cb.onResultReceived(m, extras(requestId, frameNumber), new PhysicalCaptureResultInfo[0]);
            } catch (RemoteException e) { }
        }

        private ArrayList<Integer> attachAll(CaptureRequest r, boolean once) {
            ArrayList<Integer> ids = new ArrayList<>();
            if (r == null) return ids;
            for (Surface s : r.getTargets()) {
                int id = attach(s, 0, 0, 0, once);
                if (id != 0) ids.add(id);
            }
            return ids;
        }
        private void detachAll(ArrayList<Integer> ids) { for (int id : ids) detach(id); ids.clear(); }

        public CameraMetadataNative createDefaultRequest(int template) { return defaultRequest(template); }
        public CameraMetadataNative getCameraInfo() { return characteristics(); }
        public void beginConfigure() {
            detachAll(repeatingConsumers);
            repeatingId = -1;
            for (int[] one : singles) if (one[1] != 0) detach(one[1]);
            singles.clear();
            streams.clear();
        }
        public int createStream(OutputConfiguration oc) { int id = ++nextStream; streams.put(id, oc); return id; }
        public int[] endConfigure(int mode, CameraMetadataNative params) {
            int[] ids = new int[streams.size()];
            int i = 0;
            for (int id : streams.keySet()) ids[i++] = id;
            Arrays.sort(ids);
            return ids;
        }
        public void deleteStream(int id) { streams.remove(id); }
        public void tearDown(int id) { streams.remove(id); }
        public void updateOutputConfiguration(int id, OutputConfiguration oc) { streams.put(id, oc); }
        public void finalizeOutputConfigurations(int id, OutputConfiguration oc) { streams.put(id, oc); }
        public void prepare(int id) { try { cb.onPrepared(id); } catch (RemoteException e) { } }
        public void prepare2(int id, int maxCount) { prepare(id); }
        public SubmitInfo submitRequest(CaptureRequest r, boolean streaming) {
            int id = ++nextRequest;
            if (streaming) {
                detachAll(repeatingConsumers);
                repeatingConsumers.addAll(attachAll(r, false));
                repeatingId = id;
            } else {
                for (int c : attachAll(r, true)) singles.add(new int[] { id, c });
                if (singles.isEmpty()) singles.add(new int[] { id, 0 });
            }
            return new SubmitInfo(id, frameNumber);
        }
        public SubmitInfo submitRequestList(CaptureRequest[] rs, boolean streaming) {
            SubmitInfo last = null;
            for (CaptureRequest r : rs) last = submitRequest(r, streaming);
            return last;
        }
        public long cancelRequest(int requestId) {
            if (requestId == repeatingId) { detachAll(repeatingConsumers); repeatingId = -1; }
            singles.removeIf(one -> one[0] == requestId);
            return frameNumber;
        }
        public long flush() {
            detachAll(repeatingConsumers);
            repeatingId = -1;
            singles.clear();
            try { cb.onRequestQueueEmpty(); cb.onDeviceIdle(); } catch (RemoteException e) { }
            return frameNumber;
        }
        public void waitUntilIdle() { }
        public void disconnect() {
            if (closed) return;
            closed = true;
            detachAll(repeatingConsumers);
            singles.clear();
            stop(OWNER_DEVICE);
            if (svc != null) {
                if (svc.open == this) svc.open = null;
                for (ICameraServiceListener l : new ArrayList<>(svc.listeners)) try { l.onCameraClosed("0"); } catch (RemoteException e) { }
            }
        }
        public boolean isSessionConfigurationSupported(SessionConfiguration c) { return c != null && c.getSessionType() == SessionConfiguration.SESSION_REGULAR; }
        public int createInputStream(int w, int h, int fmt) { throw new ServiceSpecificException(ICameraService.ERROR_INVALID_OPERATION, "No input stream"); }
        public Surface getInputSurface() { return null; }
        public ICameraOfflineSession switchToOffline(ICameraDeviceCallbacks cb, int[] ids) { throw new ServiceSpecificException(ICameraService.ERROR_INVALID_OPERATION, "No offline session"); }
        public void setCameraAudioRestriction(int mode) { }
        public int getGlobalAudioRestriction() { return ICameraDeviceUser.AUDIO_RESTRICTION_NONE; }
    }
}
