package com.niranjan.chargeralarm;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Surface;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Takes a photo from the FRONT (selfie) camera every 5 seconds while
 * the alarm is sounding — no preview on screen. Started by AlarmService
 * when the siren triggers, stopped when the alarm stops (unlock) or
 * after MAX_PHOTOS. Photos are saved to Pictures/ChargerAlarm so they
 * show up in the gallery.
 *
 * How it works: a dummy SurfaceTexture keeps the camera warmed up
 * (auto-exposure converges) via a repeating preview request, and a
 * still capture is issued to the ImageReader every 5 seconds.
 *
 * Notes: Android always shows the green camera dot while the camera
 * is in use (privacy, cannot be hidden). Needs the CAMERA permission
 * granted before the alarm triggers — it is requested when the app
 * opens, because the phone is locked at trigger time.
 */
public class ThiefPhotos {
    private static final int INTERVAL_MS = 5000;
    private static final int MAX_PHOTOS = 12; // 60 seconds worth

    private final Context context;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader imageReader;
    private SurfaceTexture dummyTexture;
    private Surface dummySurface;
    private int sensorOrientation = 0;
    private int photosTaken = 0;
    private boolean running = false;

    private final Runnable photoRunnable = new Runnable() {
        @Override
        public void run() {
            takePhoto();
        }
    };

    public ThiefPhotos(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Start taking photos on a background thread. Safe to call anytime. */
    public synchronized void start() {
        if (running) return;
        if (context.checkSelfPermission(android.Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            DiagLog.add("PHOTOS: no camera permission, skipping");
            return;
        }
        running = true;
        photosTaken = 0;
        thread = new HandlerThread("ThiefPhotos");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(new Runnable() {
            @Override
            public void run() {
                openCamera();
            }
        });
    }

    /** Stop taking photos and close the camera. Safe to call anytime. */
    public synchronized void stop() {
        running = false;
        if (handler != null) handler.removeCallbacks(photoRunnable);
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        session = null;
        try {
            if (device != null) device.close();
        } catch (Exception ignored) {
        }
        device = null;
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        if (dummySurface != null) {
            dummySurface.release();
            dummySurface = null;
        }
        if (dummyTexture != null) {
            dummyTexture.release();
            dummyTexture = null;
        }
        if (photosTaken > 0) {
            DiagLog.add("PHOTOS stopped, " + photosTaken + " photos taken");
        }
        cleanupThread();
    }

    private void openCamera() {
        if (!running) {
            cleanupThread();
            return;
        }
        try {
            CameraManager manager = (CameraManager)
                    context.getSystemService(Context.CAMERA_SERVICE);
            String frontId = null;
            CameraCharacteristics chars = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null
                        && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    frontId = id;
                    chars = c;
                    break;
                }
            }
            if (frontId == null) {
                DiagLog.add("PHOTOS: no front camera found");
                cleanupThread();
                return;
            }
            Integer orientation = chars.get(
                    CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation != null ? orientation : 0;
            StreamConfigurationMap map = chars.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size jpegSize = pickJpegSize(map);
            imageReader = ImageReader.newInstance(jpegSize.getWidth(),
                    jpegSize.getHeight(), ImageFormat.JPEG, 2);
            imageReader.setOnImageAvailableListener(imageListener, handler);
            // Dummy preview surface: no view, just keeps AE/AF warmed up.
            dummyTexture = new SurfaceTexture(0);
            dummyTexture.setDefaultBufferSize(640, 480);
            dummySurface = new Surface(dummyTexture);
            manager.openCamera(frontId, deviceCallback, handler);
            DiagLog.add("PHOTOS: front camera opening, jpeg "
                    + jpegSize.getWidth() + "x" + jpegSize.getHeight());
        } catch (Exception e) {
            DiagLog.add("PHOTOS start FAILED: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            cleanup();
        }
    }

    private Size pickJpegSize(StreamConfigurationMap map) {
        if (map != null) {
            Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
            if (sizes != null) {
                Size best = null;
                for (Size s : sizes) {
                    if (s.getWidth() == 1280 && s.getHeight() == 720) return s;
                    if (s.getWidth() <= 1280
                            && (best == null || s.getWidth() > best.getWidth())) {
                        best = s;
                    }
                }
                if (best != null) return best;
            }
        }
        return new Size(1280, 720);
    }

    private final CameraDevice.StateCallback deviceCallback =
            new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            device = camera;
            if (!running) {
                cleanup();
                return;
            }
            try {
                camera.createCaptureSession(
                        Arrays.asList(dummySurface, imageReader.getSurface()),
                        sessionCallback, handler);
            } catch (CameraAccessException e) {
                DiagLog.add("PHOTOS session FAILED: " + e.getMessage());
                cleanup();
            }
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            DiagLog.add("PHOTOS: camera disconnected");
            cleanup();
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            DiagLog.add("PHOTOS: camera error " + error);
            cleanup();
        }
    };

    private final CameraCaptureSession.StateCallback sessionCallback =
            new CameraCaptureSession.StateCallback() {
        @Override
        public void onConfigured(CameraCaptureSession s) {
            session = s;
            if (!running) {
                cleanup();
                return;
            }
            try {
                CaptureRequest.Builder previewBuilder =
                        device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                previewBuilder.addTarget(dummySurface);
                s.setRepeatingRequest(previewBuilder.build(), null, handler);
                handler.post(photoRunnable);
                DiagLog.add("PHOTOS: camera ready, 1 photo every 5s");
            } catch (Exception e) {
                DiagLog.add("PHOTOS preview FAILED: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
                cleanup();
            }
        }

        @Override
        public void onConfigureFailed(CameraCaptureSession s) {
            DiagLog.add("PHOTOS: session configure FAILED");
            cleanup();
        }
    };

    private void takePhoto() {
        if (!running || session == null || device == null) return;
        if (photosTaken >= MAX_PHOTOS) {
            DiagLog.add("PHOTOS: done, " + photosTaken + " photos taken");
            stop();
            return;
        }
        try {
            CaptureRequest.Builder builder = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(imageReader.getSurface());
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());
            session.capture(builder.build(), captureCallback, handler);
            photosTaken++;
            handler.postDelayed(photoRunnable, INTERVAL_MS);
        } catch (Exception e) {
            DiagLog.add("PHOTOS capture FAILED: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            handler.postDelayed(photoRunnable, INTERVAL_MS);
        }
    }

    private final CameraCaptureSession.CaptureCallback captureCallback =
            new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureFailed(CameraCaptureSession session,
                CaptureRequest request, CaptureFailure failure) {
            DiagLog.add("PHOTOS: capture failed (" + failure.getReason() + ")");
        }
    };

    private final ImageReader.OnImageAvailableListener imageListener =
            new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) {
            Image image = null;
            try {
                image = reader.acquireLatestImage();
                if (image == null) return;
                ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                savePhoto(bytes);
            } catch (Exception e) {
                DiagLog.add("PHOTOS save FAILED: " + e.getMessage());
            } finally {
                if (image != null) image.close();
            }
        }
    };

    private void savePhoto(byte[] bytes) {
        String name = "thief-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                        .format(new Date())
                + ".jpg";
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/ChargerAlarm");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                ContentResolver resolver = context.getContentResolver();
                Uri uri = resolver.insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new Exception("MediaStore insert failed");
                OutputStream os = resolver.openOutputStream(uri);
                if (os == null) throw new Exception("cannot open photo file");
                os.write(bytes);
                os.close();
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                resolver.update(uri, done, null, null);
                DiagLog.add("PHOTO saved: " + uri);
            } else {
                File dir = new File(context.getExternalFilesDir(
                        Environment.DIRECTORY_PICTURES), "ChargerAlarm");
                dir.mkdirs();
                File file = new File(dir, name);
                FileOutputStream fos = new FileOutputStream(file);
                fos.write(bytes);
                fos.close();
                DiagLog.add("PHOTO saved: " + file.getAbsolutePath());
            }
        } catch (Exception e) {
            DiagLog.add("PHOTOS save FAILED: " + e.getMessage());
        }
    }

    /** EXIF orientation so the photo shows upright in the gallery. */
    private int jpegOrientation() {
        int rotation = 0;
        WindowManager wm = (WindowManager)
                context.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null && wm.getDefaultDisplay() != null) {
            rotation = wm.getDefaultDisplay().getRotation() * 90;
        }
        // Front camera: (sensor - device rotation + 360) % 360.
        return (sensorOrientation - rotation + 360) % 360;
    }

    /** Tear everything down after a failure. */
    private void cleanup() {
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        session = null;
        try {
            if (device != null) device.close();
        } catch (Exception ignored) {
        }
        device = null;
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        if (dummySurface != null) {
            dummySurface.release();
            dummySurface = null;
        }
        if (dummyTexture != null) {
            dummyTexture.release();
            dummyTexture = null;
        }
        cleanupThread();
    }

    private void cleanupThread() {
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            handler = null;
        }
    }
}
