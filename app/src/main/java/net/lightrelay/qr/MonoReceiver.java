package net.lightrelay.qr;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

final class MonoReceiver {
    final TextureView preview;
    final Inbox inbox;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Consumer<ReceivePanel.State> update;
    private final Object scanGate = new Object();
    private volatile int generation;
    private Scanner scanner;
    private SurfaceTexture surface;
    private SurfaceTexture retired;
    private boolean wanted, running, closing, front, opened;
    private int rotation, width, height;
    private float zoom = 1f;
    private long started, startBytes;
    private String error = "";

    MonoReceiver(Context context, Inbox inbox, Consumer<ReceivePanel.State> update) {
        this.inbox = inbox;
        this.update = update;
        ScaleGestureDetector scale = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector detector) {
                if (scanner == null) return false;
                zoom = Math.max(1f, Math.min(8f, zoom * detector.getScaleFactor()));
                scanner.zoom(zoom);
                return true;
            }
        });
        preview = new TextureView(context) {
            private boolean pinching;

            @Override public boolean onTouchEvent(MotionEvent event) {
                scale.onTouchEvent(event);
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    pinching = false;
                } else if (event.getPointerCount() > 1 && !pinching) {
                    pinching = true;
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.onTouchEvent(cancel);
                    cancel.recycle();
                }
                return pinching || super.onTouchEvent(event);
            }
        };
        preview.setContentDescription("相机取景框，点按对焦，双指缩放");
        preview.setOnClickListener(view -> { if (scanner != null) scanner.focus(); });
        preview.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> fit());
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int w, int h) { open(); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int w, int h) { fit(); }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                if (surface != texture) return true;
                retired = texture;
                closeScanner();
                return false;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
        });
    }

    void start(int displayRotation) {
        if (inbox.verified()) return;
        rotation = displayRotation;
        wanted = true;
        error = "";
        open();
        publish();
    }

    void pause() {
        wanted = false;
        error = "";
        closeScanner();
        publish();
    }

    void flip() {
        if (!wanted) return;
        front = !front;
        zoom = 1f;
        closeScanner();
        open();
        publish();
    }

    void rotate(int displayRotation) {
        if (rotation == displayRotation) return;
        rotation = displayRotation;
        if (!wanted) return;
        closeScanner();
        open();
        publish();
    }

    void resetView() {
        zoom = 1f;
        if (scanner != null) scanner.zoom(zoom);
    }

    void clear() {
        wanted = false;
        error = "";
        closeScanner();
        opened = false;
        started = 0;
        inbox.clear();
        publish();
    }

    void publish() {
        ReceivePanel.State state = new ReceivePanel.State();
        state.mode = "黑白";
        state.error = error;
        state.active = running;
        state.starting = wanted && !running;
        state.paused = opened && !wanted;
        synchronized (inbox) {
            Protocol.Header header = inbox.header();
            if (header != null) {
                state.name = header.name;
                state.complete = inbox.verified();
                state.bytes = inbox.bytes();
                state.total = header.size;
                state.progress = state.complete ? 1000 : header.count == 0 ? 0 : 1000 * inbox.count() / header.count;
                state.canCopy = header.kind == Protocol.TEXT && header.size <= 256 * 1024;
                state.canInstall = header.kind == Protocol.APK || header.kind == Protocol.SPLIT;
                long elapsed = SystemClock.elapsedRealtime() - started;
                if ((running || state.complete) && started > 0 && elapsed > 0 && state.bytes > startBytes) {
                    state.rate = (state.bytes - startBytes) * 1000 / elapsed;
                    if (!state.complete && state.rate > 0) state.eta = (state.total - state.bytes + state.rate - 1) / state.rate;
                }
            }
        }
        update.accept(state);
    }

    private void open() {
        if (!wanted || scanner != null || closing || !preview.isAvailable() || inbox.verified()) return;
        int current = ++generation;
        started = SystemClock.elapsedRealtime();
        startBytes = inbox.bytes();
        surface = preview.getSurfaceTexture();
        scanner = new Scanner(surface, front, rotation, new Scanner.Listener() {
            @Override public void previewSize(int w, int h) {
                ui.post(() -> {
                    if (current != generation) return;
                    width = w;
                    height = h;
                    running = true;
                    opened = true;
                    fit();
                    if (zoom != 1f) scanner.zoom(zoom);
                    publish();
                });
            }

            @Override public void packets(List<Protocol.Packet> packets) {
                try {
                    boolean changed = false;
                    synchronized (scanGate) {
                        if (current != generation) return;
                        for (Protocol.Packet packet : packets) changed |= inbox.accept(packet);
                    }
                    if (changed) ui.post(() -> {
                        if (current != generation) return;
                        if (inbox.verified()) {
                            wanted = false;
                            closeScanner();
                        }
                        publish();
                    });
                } catch (IOException | IllegalArgumentException e) {
                    error(e.getMessage() == null ? "接收失败" : e.getMessage());
                }
            }

            @Override public void error(String message) {
                ui.post(() -> {
                    if (current != generation) return;
                    wanted = false;
                    error = message;
                    if (front && "未找到前置相机".equals(message)) front = false;
                    closeScanner();
                    publish();
                });
            }
        });
    }

    private void closeScanner() {
        running = false;
        if (scanner == null) return;
        Scanner old = scanner;
        scanner = null;
        synchronized (scanGate) { ++generation; }
        closing = true;
        old.close(() -> {
            try { inbox.pause(); } catch (IOException ignored) {}
            ui.post(() -> {
                if (retired != null) {
                    retired.release();
                    retired = null;
                }
                surface = null;
                closing = false;
                open();
            });
        });
    }

    private void fit() {
        if (width <= 0 || height <= 0 || preview.getWidth() == 0 || preview.getHeight() == 0) return;
        float viewRatio = (float) preview.getWidth() / preview.getHeight();
        float cameraRatio = (float) width / height;
        Matrix matrix = new Matrix();
        matrix.setScale(Math.min(1f, cameraRatio / viewRatio), Math.min(1f, viewRatio / cameraRatio),
            preview.getWidth() / 2f, preview.getHeight() / 2f);
        preview.setTransform(matrix);
    }
}
