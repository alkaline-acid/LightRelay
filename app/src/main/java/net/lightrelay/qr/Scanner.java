package net.lightrelay.qr;

import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import java.util.Comparator;
import java.util.List;

@SuppressWarnings("deprecation")
final class Scanner {
    interface Listener {
        void packets(List<Protocol.Packet> packets);
        void error(String message);
        void previewSize(int width, int height);
    }

    private final HandlerThread thread = new HandlerThread("光传相机");
    private final Handler handler;
    private final Listener listener;
    private volatile boolean closed;
    private Camera camera;

    Scanner(SurfaceTexture surface, boolean front, int rotation, Listener listener) {
        this.listener = listener;
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> open(surface, front, rotation));
    }

    private void open(SurfaceTexture surface, boolean front, int rotation) {
        if (closed) return;
        try {
            int id = -1;
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == (front ? Camera.CameraInfo.CAMERA_FACING_FRONT : Camera.CameraInfo.CAMERA_FACING_BACK)) {
                    id = i;
                    break;
                }
            }
            if (id < 0) throw new IllegalStateException(front ? "未找到前置相机" : "未找到后置相机");
            camera = Camera.open(id);
            camera.setErrorCallback((error, ignored) -> {
                if (!closed) listener.error("相机已断开，请重新启动");
            });
            Camera.Parameters params = camera.getParameters();
            Camera.Size best = params.getSupportedPreviewSizes().stream()
                .min(Comparator.comparingDouble(size -> {
                    int shortSide = Math.min(size.width, size.height);
                    double ratio = (double) Math.max(size.width, size.height) / shortSide;
                    double samplingCost = shortSide < 720
                        ? .5 + (720 - shortSide) / 160.0 : Math.abs(shortSide - 864) / 540.0;
                    return samplingCost + .4 * Math.abs(ratio - 4.0 / 3);
                })).orElse(params.getPreviewSize());
            params.setPreviewFormat(android.graphics.ImageFormat.NV21);
            params.setPreviewSize(best.width, best.height);
            List<String> focus = params.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            camera.setParameters(params);
            Camera.Size actual = camera.getParameters().getPreviewSize();
            int degrees = rotation * 90;
            int orientation = front ? (720 - info.orientation - degrees) % 360
                : (360 + info.orientation - degrees) % 360;
            camera.setDisplayOrientation(orientation);
            boolean swapped = orientation % 180 != 0;
            camera.setPreviewTexture(surface);
            Optical.Receiver decoder = new Optical.Receiver();
            camera.setPreviewCallbackWithBuffer((bytes, source) -> {
                if (closed || bytes == null) return;
                try {
                    List<Protocol.Packet> packets = decoder.scan(bytes, actual.width, actual.height);
                    if (!packets.isEmpty() && !closed) listener.packets(packets);
                } catch (RuntimeException ignored) {
                    // A dropped camera frame can be read again on the next loop.
                } finally {
                    if (!closed) {
                        try { source.addCallbackBuffer(bytes); }
                        catch (RuntimeException e) { listener.error("相机预览已停止，请重新启动"); }
                    }
                }
            });
            camera.addCallbackBuffer(new byte[actual.width * actual.height * 3 / 2]);
            camera.startPreview();
            listener.previewSize(swapped ? actual.height : actual.width, swapped ? actual.width : actual.height);
        } catch (Exception problem) {
            release();
            if (!closed) listener.error(problem.getMessage() == null ? "无法启动相机" : problem.getMessage());
        }
    }

    void focus() {
        if (!closed) handler.post(() -> {
            if (camera == null || closed) return;
            try {
                camera.cancelAutoFocus();
                camera.autoFocus((ok, device) -> {});
            } catch (RuntimeException ignored) {}
        });
    }

    void zoom(float factor) {
        if (!closed) handler.post(() -> {
            if (camera == null || closed) return;
            try {
                Camera.Parameters params = camera.getParameters();
                if (!params.isZoomSupported()) return;
                List<Integer> ratios = params.getZoomRatios();
                int target = Math.round(factor * 100);
                int index = 0;
                while (index < params.getMaxZoom()
                    && Math.abs(ratios.get(index + 1) - target) < Math.abs(ratios.get(index) - target)) index++;
                params.setZoom(index);
                camera.setParameters(params);
            } catch (RuntimeException ignored) {}
        });
    }

    void close(Runnable after) {
        closed = true;
        handler.post(() -> {
            try { release(); }
            finally {
                try { after.run(); }
                finally { thread.quitSafely(); }
            }
        });
    }

    private void release() {
        if (camera == null) return;
        Camera active = camera;
        camera = null;
        try { active.setPreviewCallbackWithBuffer(null); } catch (RuntimeException ignored) {}
        try { active.stopPreview(); } catch (RuntimeException ignored) {}
        try { active.release(); } catch (RuntimeException ignored) {}
    }
}
