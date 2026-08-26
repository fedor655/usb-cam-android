package dev.minendo.scope;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.herohan.uvcapp.CameraException;
import com.herohan.uvcapp.CameraHelper;
import com.herohan.uvcapp.ICameraHelper;
import com.serenegiant.usb.IFrameCallback;
import com.serenegiant.usb.Size;
import com.serenegiant.usb.UVCCamera;
import com.serenegiant.widget.AspectRatioSurfaceView;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * A USB (UVC) endoscope viewer: live preview, stills and muted video.
 *
 * Frames are taken from the camera as RGBA and drawn here rather than handed to the
 * library's renderer, because a frame damaged in transit over USB has to be dropped
 * before it reaches the screen and the library has no idea which those are. See
 * {@link SeamDetector} for how damage is recognised and {@link FrameRecorder} for why
 * recording is fed the same way.
 */
public class MainActivity extends Activity implements ICameraHelper.StateCallback {

    private static final String TAG = "MinScope";

    /** Album name under Pictures/ and Movies/. */
    private static final String ALBUM = "UsbCamMin";

    /** Private to this app; the intent carrying it is explicit. */
    private static final String ACTION_USB_PERMISSION = "dev.minendo.scope.USB_PERMISSION";

    private static final int REQUEST_CAMERA = 1;

    /**
     * The library registers its USB receiver asynchronously and rescans shortly after,
     * reporting what it finds through onAttach. We only step in if that never happens.
     */
    private static final long ADOPT_DELAY_MS = 700;
    private static final int ADOPT_MAX_ATTEMPTS = 5;

    /** Above this, a frame costs more to copy and check than the filter is worth. */
    private static final int MAX_FILTERED_PIXELS = 1280 * 720;

    private ICameraHelper cameraHelper;
    private AspectRatioSurfaceView preview;
    private TextView status;
    private View controls;
    private Button recordButton;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SeamDetector detector = new SeamDetector();
    private final FrameRecorder recorder = new FrameRecorder();

    private boolean surfaceReady;
    private boolean cameraReady;
    private String selectedDeviceName;
    private int adoptAttempts;

    private int frameWidth;
    private int frameHeight;
    private Bitmap frameBitmap;
    private final Object bitmapLock = new Object();

    private int dropped;
    private int shown;
    private long statsWindowStart;
    private int arrived;
    private long detectNs, renderNs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        preview = findViewById(R.id.preview);
        status = findViewById(R.id.status);
        controls = findViewById(R.id.controls);
        recordButton = findViewById(R.id.btn_record);

        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                surfaceReady = true;
                startFrameFlowIfReady();
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceReady = false;
            }
        });

        findViewById(R.id.btn_photo).setOnClickListener(v -> takePhoto());
        recordButton.setOnClickListener(v -> toggleRecording());
    }

    /**
     * The activity is singleTop, so plugging a camera in while it is already open
     * arrives here instead of stacking a second copy that fights for the device.
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        scheduleAdopt();
    }

    @Override
    protected void onStart() {
        super.onStart();
        say("start");
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            // Since Android 14 the system needs this before it will hand over a USB
            // video device - without it the access request is refused with no prompt.
            status.setText(R.string.status_needs_camera);
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA);
            return;
        }
        beginSession();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQUEST_CAMERA) {
            return;
        }
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            status.setText(R.string.status_waiting);
            beginSession();
        } else {
            status.setText(R.string.status_needs_camera);
        }
    }

    private void beginSession() {
        if (cameraHelper != null) {
            return;
        }
        registerReceiver(permissionReceiver,
                new IntentFilter(ACTION_USB_PERMISSION), RECEIVER_NOT_EXPORTED);
        cameraHelper = new CameraHelper();
        cameraHelper.setStateCallback(this);
        scheduleAdopt();
    }

    @Override
    protected void onStop() {
        super.onStop();
        cameraReady = false;
        selectedDeviceName = null;
        ui.removeCallbacks(adoptRunnable);
        if (recorder.isRecording()) {
            recorder.stop();
        }
        try {
            unregisterReceiver(permissionReceiver);
        } catch (IllegalArgumentException ignored) {
            // never registered
        }
        if (cameraHelper != null) {
            cameraHelper.release();
            cameraHelper = null;
        }
        detector.reset();
        showControls(false);
        status.setText(R.string.status_waiting);
    }

    // --- finding the camera -----------------------------------------------------------

    private void scheduleAdopt() {
        adoptAttempts = 0;
        ui.removeCallbacks(adoptRunnable);
        ui.postDelayed(adoptRunnable, ADOPT_DELAY_MS);
    }

    private final Runnable adoptRunnable = new Runnable() {
        @Override
        public void run() {
            if (cameraHelper == null || selectedDeviceName != null) {
                return; // onAttach got there first, which is the usual case
            }
            adoptAttempts++;
            List<UsbDevice> devices = cameraHelper.getDeviceList();
            if (devices != null && !devices.isEmpty()) {
                select(devices.get(0));
                return;
            }
            say("no camera yet (try " + adoptAttempts + ")");
            if (adoptAttempts < ADOPT_MAX_ATTEMPTS) {
                ui.postDelayed(this, ADOPT_DELAY_MS);
            }
        }
    };

    /**
     * Hands a device to the library at most once, after securing access ourselves.
     * The library's own request goes through a receiver registered with an implicit
     * intent, which recent Android refuses without ever showing a prompt.
     */
    private void select(UsbDevice device) {
        if (device.getDeviceName().equals(selectedDeviceName)) {
            return;
        }
        selectedDeviceName = device.getDeviceName();
        status.setText(R.string.status_connecting);
        say("selecting " + device.getProductName());

        UsbManager usb = (UsbManager) getSystemService(USB_SERVICE);
        if (usb == null) {
            return;
        }
        if (usb.hasPermission(device)) {
            cameraHelper.selectDevice(device);
        } else {
            Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
            usb.requestPermission(device, PendingIntent.getBroadcast(this, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE));
        }
    }

    private final BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!ACTION_USB_PERMISSION.equals(intent.getAction())) {
                return;
            }
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean granted =
                    intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            say("access " + (granted ? "granted" : "denied"));
            if (granted && device != null && cameraHelper != null) {
                cameraHelper.selectDevice(device);
            } else {
                selectedDeviceName = null;
                status.setText(R.string.status_permission);
            }
        }
    };

    // --- ICameraHelper.StateCallback ---------------------------------------------------

    @Override
    public void onAttach(UsbDevice device) {
        select(device);
    }

    @Override
    public void onDeviceOpen(UsbDevice device, boolean isFirstOpen) {
        Size size = largestUsableSize();
        if (size != null) {
            cameraHelper.openCamera(size);
        } else {
            cameraHelper.openCamera();
        }
    }

    @Override
    public void onCameraOpen(UsbDevice device) {
        cameraHelper.startPreview();
        cameraReady = true;
        try {
            cameraHelper.getVideoCaptureConfig().setAudioCaptureEnable(false);
        } catch (Exception e) {
            Log.w(TAG, "could not disable audio capture", e);
        }
        Size size = cameraHelper.getPreviewSize();
        if (size != null) {
            frameWidth = size.width;
            frameHeight = size.height;
            preview.setAspectRatio(size.width, size.height);
            // Keep the drawing buffer at frame size: blitting 1:1 costs almost nothing
            // and the scale up to the view is done by the compositor on the GPU.
            // Drawing into a full-screen buffer instead put ~20ms of software scaling
            // on the camera callback thread and halved the frame rate.
            preview.getHolder().setFixedSize(size.width, size.height);
            say("preview " + size.width + "x" + size.height);
        }
        detector.reset();
        startFrameFlowIfReady();
        showControls(true);
    }

    @Override
    public void onCameraClose(UsbDevice device) {
        cameraReady = false;
        showControls(false);
    }

    @Override
    public void onDeviceClose(UsbDevice device) {
    }

    @Override
    public void onDetach(UsbDevice device) {
        cameraReady = false;
        selectedDeviceName = null;
        if (recorder.isRecording()) {
            recorder.stop();
        }
        showControls(false);
        status.setText(R.string.status_detached);
    }

    @Override
    public void onCancel(UsbDevice device) {
        selectedDeviceName = null;
        status.setText(R.string.status_permission);
    }

    @Override
    public void onError(UsbDevice device, CameraException e) {
        Log.e(TAG, "camera error", e);
        cameraReady = false;
        showControls(false);
        status.setText(R.string.status_error);
    }

    /** Picks the sharpest mode the tear filter can still keep up with. */
    private Size largestUsableSize() {
        List<Size> sizes = cameraHelper.getSupportedSizeList();
        Size best = null;
        if (sizes != null) {
            for (Size s : sizes) {
                int pixels = s.width * s.height;
                if (pixels > MAX_FILTERED_PIXELS) {
                    continue;
                }
                if (best == null || pixels > best.width * best.height) {
                    best = s;
                }
            }
        }
        return best;
    }

    // --- the frame path ----------------------------------------------------------------

    private void startFrameFlowIfReady() {
        if (!surfaceReady || !cameraReady || cameraHelper == null || frameWidth <= 0) {
            return;
        }
        statsWindowStart = System.currentTimeMillis();
        cameraHelper.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_RGBX);
        runOnUiThread(() -> status.setText(""));
    }

    private final IFrameCallback frameCallback = new IFrameCallback() {
        @Override
        public void onFrame(ByteBuffer frame) {
            long t0 = System.nanoTime();
            boolean damaged = detector.isDamaged(frame, frameWidth, frameHeight);
            long t1 = System.nanoTime();
            detectNs += t1 - t0;
            arrived++;
            if (damaged) {
                dropped++;
                return;
            }
            shown++;
            long t2 = System.nanoTime();
            renderFrame(frame);
            renderNs += System.nanoTime() - t2;
            if (recorder.isRecording()) {
                recorder.submit(frame);
            }
            reportRate();
        }
    };

    private void reportRate() {
        long now = System.currentTimeMillis();
        long elapsed = now - statsWindowStart;
        if (elapsed < 5000) {
            return;
        }
        Log.i(TAG, String.format(Locale.US,
                "%.1f fps in, %.1f shown, %d dropped, thr %.1f | detect %.1fms render %.1fms",
                arrived * 1000f / elapsed, shown * 1000f / elapsed, dropped,
                detector.threshold(),
                arrived > 0 ? detectNs / 1e6f / arrived : 0,
                shown > 0 ? renderNs / 1e6f / shown : 0));
        shown = 0;
        dropped = 0;
        arrived = 0;
        detectNs = 0;
        renderNs = 0;
        statsWindowStart = now;
    }

    /** Draws one intact frame. Synchronized: frame callbacks are not single-threaded. */
    private synchronized void renderFrame(ByteBuffer rgba) {
        if (frameBitmap == null || frameBitmap.getWidth() != frameWidth
                || frameBitmap.getHeight() != frameHeight) {
            frameBitmap = Bitmap.createBitmap(frameWidth, frameHeight,
                    Bitmap.Config.ARGB_8888);
        }
        rgba.rewind();
        synchronized (bitmapLock) {
            frameBitmap.copyPixelsFromBuffer(rgba);
        }
        rgba.rewind();

        Surface surface = preview.getHolder().getSurface();
        if (surface == null || !surface.isValid()) {
            return;
        }
        Canvas canvas = null;
        try {
            canvas = surface.lockCanvas(null);
            if (canvas == null) {
                return;
            }
            canvas.drawBitmap(frameBitmap, 0f, 0f, null);
        } catch (Exception e) {
            Log.w(TAG, "render failed", e);
        } finally {
            if (canvas != null) {
                try {
                    surface.unlockCanvasAndPost(canvas);
                } catch (Exception ignored) {
                    // surface went away mid-frame
                }
            }
        }
    }

    private void showControls(boolean visible) {
        runOnUiThread(() -> {
            controls.setVisibility(visible ? View.VISIBLE : View.GONE);
            recordButton.setText(R.string.action_record);
        });
    }

    // --- capture ------------------------------------------------------------------------

    /** Saves the most recent frame that passed the seam check. */
    private void takePhoto() {
        Bitmap snapshot;
        synchronized (bitmapLock) {
            if (frameBitmap == null) {
                Toast.makeText(this, R.string.toast_no_camera, Toast.LENGTH_SHORT).show();
                return;
            }
            snapshot = frameBitmap.copy(Bitmap.Config.ARGB_8888, false);
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, timestamp() + ".jpg");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/" + ALBUM);
        try {
            Uri uri = getContentResolver()
                    .insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new java.io.IOException("MediaStore refused the insert");
            }
            OutputStream out = getContentResolver().openOutputStream(uri);
            snapshot.compress(Bitmap.CompressFormat.JPEG, 92, out);
            out.close();
            Toast.makeText(this, R.string.toast_photo_saved, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.e(TAG, "photo failed", e);
            Toast.makeText(this, R.string.toast_save_failed, Toast.LENGTH_SHORT).show();
        } finally {
            snapshot.recycle();
        }
    }

    private void toggleRecording() {
        if (recorder.isRecording()) {
            Uri saved = recorder.stop();
            recordButton.setText(R.string.action_record);
            Toast.makeText(this,
                    saved != null ? R.string.toast_video_saved : R.string.toast_save_failed,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (frameWidth <= 0) {
            Toast.makeText(this, R.string.toast_no_camera, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            // Filtering drops frames, so the nominal rate is below the camera's.
            recorder.start(getContentResolver(), timestamp() + ".mp4", ALBUM,
                    frameWidth, frameHeight, 24,
                    Math.max(2_000_000, frameWidth * frameHeight * 4));
            recordButton.setText(R.string.action_stop);
        } catch (Exception e) {
            Log.e(TAG, "could not start recording", e);
            Toast.makeText(this, R.string.toast_save_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private String timestamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    /** One step of the connection sequence. Visible with: adb logcat -s MinScope */
    private void say(String line) {
        Log.i(TAG, line);
    }
}
