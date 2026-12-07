package net.lightrelay.qr;

import android.Manifest;
import android.content.Intent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.view.WindowManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Surface;
import android.util.ArrayMap;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.*;
import android.widget.LinearLayout;
import android.widget.Toast;
import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.google.android.material.R;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.*;
import java.util.Collections;
import java.util.Locale;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

public final class TransferActivity extends AppCompatActivity {
    private static final String HOST = "airscan.invalid", BASE = "https://" + HOST + "/";
    // CIMBAR has a 25-bit compressed length. Leave room for compression overhead and metadata.
    static final long CIMBAR_SAFE_FILE_LIMIT = 31L * 1024 * 1024;
    private static final int SAVE = 72, CAMERA = 73;

    enum Profile {
        B(68, "B · 推荐"), BU(66, "Bu · 低分辨率"), BM(67, "Bm · 矩形画幅"), LEGACY(4, "4C · 旧版兼容");

        final int code;
        final String label;

        Profile(int code, String label) {
            this.code = code;
            this.label = label;
        }

        static Profile fromCode(int code) {
            for (Profile profile : values()) if (profile.code == code) return profile;
            return B;
        }
    }

    static Intent send(Context context, Profile profile, int fps, Payloads source) {
        return new Intent(context, TransferActivity.class).putExtra("profile", profile.code).putExtra("fps", fps)
            .putExtra("fileName", source.file.getName()).putExtra("manifest", source.header.packet());
    }

    static Intent receive(Context context, boolean color) {
        return new Intent(context, TransferActivity.class).putExtra("receiving", true).putExtra("color", color);
    }

    private final Export export = new Export();
    private final ExecutorService files = Executors.newSingleThreadExecutor();
    private WebView web;
    private MaterialToolbar toolbar;
    private OnBackPressedCallback exitFullscreen;
    private OnBackPressedCallback completingAction;
    private MonoReceiver mono;
    private ReceivePanel receivePanel;
    private ReceivePanel.State receiveState = new ReceivePanel.State();
    private boolean receiving, color, loading, busy, resumed, autoStart, cameraPermissionPending;
    private boolean selectingSave, restoring;
    private Uri pendingSave;
    private Payloads prepared;

    @Override @SuppressWarnings("SetJavaScriptEnabled")
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        EdgeToEdge.enable(this);
        receiving = getIntent().getBooleanExtra("receiving", false);
        color = !receiving || getIntent().getBooleanExtra("color", true);
        autoStart = receiving && state == null;
        loading = receiving && color;
        selectingSave = state != null && state.getBoolean("selectingSave");
        String savedUri = state == null ? null : state.getString("pendingSave");
        pendingSave = savedUri == null ? null : Uri.parse(savedUri);
        busy = selectingSave || pendingSave != null;
        receiveState.mode = color ? "彩色" : "黑白";
        if (!receiving) {
            prepared = Payloads.restore(this, getIntent().getStringExtra("fileName"),
                getIntent().getByteArrayExtra("manifest"));
            if (prepared == null) {
                Toast.makeText(this, "待发送文件已不可用，请重新选择", Toast.LENGTH_LONG).show();
                finish();
                return;
            }
            WindowManager.LayoutParams window = getWindow().getAttributes();
            window.screenBrightness = 1f;
            getWindow().setAttributes(window);
        }
        if (!receiving) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int surface = theme(R.attr.colorSurface);
        int foreground = theme(R.attr.colorOnSurface);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(surface);
        toolbar = new MaterialToolbar(this);
        toolbar.setTitle(receiving ? "接收" : "彩色发送");
        toolbar.setTitleTextColor(foreground);
        toolbar.setNavigationIcon(net.lightrelay.qr.R.drawable.ic_back);
        toolbar.setNavigationIconTint(foreground);
        toolbar.setNavigationContentDescription(receiving ? "返回接收" : "返回发送");
        toolbar.setNavigationOnClickListener(v -> { if (!busy) finish(); });
        layout.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
        if (color) {
            web = new WebView(this);
            web.setBackgroundColor(receiving ? 0xff000000 : surface);
        } else {
            mono = new MonoReceiver(this, ((LightRelayApp) getApplication()).inbox(), this::receiveChanged);
        }
        View body = receiving ? createReceivePanel(color ? web : mono.preview) : web;
        layout.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(layout);
        exitFullscreen = new OnBackPressedCallback(false) {
            @Override public void handleOnBackPressed() { setSendFullscreen(false); }
        };
        getOnBackPressedDispatcher().addCallback(this, exitFullscreen);
        completingAction = new OnBackPressedCallback(receiving && busy) {
            @Override public void handleOnBackPressed() { }
        };
        getOnBackPressedDispatcher().addCallback(this, completingAction);
        ViewCompat.setOnApplyWindowInsetsListener(layout, (view, insets) -> {
            androidx.core.graphics.Insets safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(layout);
        if (!color) {
            mono.publish();
            return;
        }
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.addJavascriptInterface(export, "LightRelayAndroid");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (!local(uri) || !"GET".equals(request.getMethod())) return missing();
                String path = uri.getPath();
                if ("/prepared".equals(path)) {
                    if (prepared != null) try {
                        return new WebResourceResponse("application/octet-stream", null, new FileInputStream(prepared.file));
                    } catch (IOException ignored) {}
                    return missing();
                }
                String type;
                if ("/index.html".equals(path)) type = "text/html";
                else if ("/cimbar_js.2026-11-18T0531.wasm".equals(path)) type = "application/wasm";
                else if ("/cimbar_js.js".equals(path) || "/resume.js".equals(path)) type = "application/javascript";
                else return missing();
                try {
                    return new WebResourceResponse(type, type.equals("application/wasm") ? null : "UTF-8",
                        getAssets().open("cimbar" + path));
                } catch (IOException e) { return missing(); }
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (!BASE.concat("index.html").equals(url)) return;
                Profile profile = Profile.fromCode(getIntent().getIntExtra("profile", Profile.B.code));
                int fps = Math.max(5, Math.min(20, getIntent().getIntExtra("fps", 10)));
                int encodeId = prepared == null ? -1 : prepared.header.id.hashCode() & 127;
                call("window.lightRelaySetup(" + receiving + ","
                    + JSONObject.quote(prepared == null ? "" : prepared.header.name)
                    + "," + profile.code + "," + fps + "," + encodeId + ","
                    + palette() + "," + receiving + ")");
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> requestCamera(request));
            }

        });
        web.loadUrl(BASE + "index.html");
    }

    private int theme(int attr) { return MaterialColors.getColor(this, attr, "CIMBAR"); }
    private JSONObject palette() {
        ArrayMap<String, String> colors = new ArrayMap<>();
        colors.put("--bg", css(theme(R.attr.colorSurface)));
        colors.put("--card", css(theme(R.attr.colorSurfaceContainer)));
        colors.put("--ink", css(theme(R.attr.colorOnSurface)));
        colors.put("--ink2", css(theme(R.attr.colorOnSurfaceVariant)));
        colors.put("--line", css(theme(R.attr.colorOutlineVariant)));
        colors.put("--outline", css(theme(R.attr.colorOutline)));
        colors.put("--blue", css(theme(androidx.appcompat.R.attr.colorPrimary)));
        colors.put("--on-primary", css(theme(R.attr.colorOnPrimary)));
        colors.put("--tonal", css(theme(R.attr.colorSecondaryContainer)));
        colors.put("--on-tonal", css(theme(R.attr.colorOnSecondaryContainer)));
        colors.put("--error", css(theme(androidx.appcompat.R.attr.colorError)));
        return new JSONObject(colors);
    }

    private void setSendFullscreen(boolean enabled) {
        if (receiving || web == null || isFinishing()) return;
        exitFullscreen.setEnabled(enabled);
        toolbar.setVisibility(enabled ? View.GONE : View.VISIBLE);
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), web);
        if (enabled) {
            bars.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsetsCompat.Type.systemBars());
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars());
        }
        call("window.lightRelaySetFullscreen(" + enabled + ")");
    }
    private static String css(int color) {
        return String.format(java.util.Locale.ROOT, "#%06X", color & 0xffffff);
    }
    private static boolean local(Uri uri) {
        return "https".equals(uri.getScheme()) && HOST.equals(uri.getHost()) && uri.getPort() == -1;
    }
    private static WebResourceResponse missing() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", Collections.emptyMap(),
            new ByteArrayInputStream(new byte[0]));
    }

    private View createReceivePanel(View preview) {
        receivePanel = new ReceivePanel(this, preview, new ReceivePanel.Actions() {
            @Override public void toggleCamera() {
                if (receiveState.active || receiveState.starting) pauseReceive();
                else startReceive();
            }

            @Override public void flipCamera() {
                if (color) call("window.lightRelayReceive('flip')");
                else mono.flip();
            }

            @Override public void resetView() {
                if (color) call("window.lightRelayReceive('view')");
                else mono.resetView();
            }

            @Override public void clear() { confirmClear(); }
            @Override public void save() { chooseDestination(); }
            @Override public void copy() { copyText(); }
            @Override public void install() { installReceived(); }
        });
        renderReceive();
        return receivePanel;
    }

    private void receiveChanged(ReceivePanel.State state) {
        boolean newText = mono != null && state.complete && state.canCopy && !receiveState.complete;
        receiveState = state;
        renderReceive();
        if (newText) {
            try (Reader reader = Files.newBufferedReader(mono.inbox.payload.toPath(), StandardCharsets.UTF_8)) {
                char[] snippet = new char[4096];
                int length = reader.read(snippet);
                receivePanel.setTextPreview(length > 0 ? new String(snippet, 0, length) : "");
            } catch (IOException ignored) {}
        }
        if (state.active || state.starting) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void renderReceive() {
        if (receivePanel != null) receivePanel.render(receiveState, loading || cameraPermissionPending, busy);
    }

    private void maybeAutoStart() {
        if (!resumed || !autoStart || loading) return;
        autoStart = false;
        if (!receiveState.complete) startReceive();
    }

    private void startReceive() {
        if (!resumed || loading || busy || receiveState.complete) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermissionPending = true;
            renderReceive();
            requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA);
        } else if (color) {
            receiveState.starting = true;
            renderReceive();
            call("window.lightRelayReceive('start')");
        } else mono.start(displayRotation());
    }

    private int displayRotation() {
        android.view.Display display = getWindow().getDecorView().getDisplay();
        return display == null ? Surface.ROTATION_0 : display.getRotation();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        if (mono != null) mono.rotate(displayRotation());
    }

    private void pauseReceive() {
        if (color) call("if (window.lightRelayReceive) window.lightRelayReceive('pause')");
        else mono.pause();
    }

    private void confirmClear() {
        new MaterialAlertDialogBuilder(this).setTitle("清空接收进度？")
            .setMessage("清空后，需要从头扫描当前传输。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空", (dialog, which) -> {
                if (busy || loading) return;
                if (color) call("window.lightRelayReceive('clear')");
                else mono.clear();
            }).show();
    }

    private void requestCamera(PermissionRequest request) {
        if (receiving && resumed && local(request.getOrigin())
            && java.util.Arrays.asList(request.getResources()).contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
            && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            request.grant(new String[] {PermissionRequest.RESOURCE_VIDEO_CAPTURE});
        } else request.deny();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != CAMERA || !receiving) return;
        cameraPermissionPending = false;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            if (resumed) startReceive();
            else autoStart = true;
        } else {
            receiveState.error = "请允许光传使用相机";
            renderReceive();
        }
    }

    private static String mime(String name) {
        String extension = android.webkit.MimeTypeMap.getFileExtensionFromUrl(Uri.encode(name, "."))
            .toLowerCase(Locale.ROOT);
        if ("apks".equals(extension)) return "application/zip";
        String type = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return type == null ? "application/octet-stream" : type;
    }

    private void chooseDestination() {
        if (busy || !receiveState.complete) return;
        if (receiveState.total > Protocol.LIMIT) {
            toast("文件超出 128 MiB 保存上限");
            return;
        }
        String name = Protocol.safeName(receiveState.name);
        Intent action = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime(name)).putExtra(Intent.EXTRA_TITLE, name);
        try {
            setBusy(true);
            selectingSave = true;
            startActivityForResult(action, SAVE);
        } catch (ActivityNotFoundException e) {
            selectingSave = false;
            setBusy(false);
            toast("未找到系统文件保存器");
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("selectingSave", selectingSave);
        if (pendingSave != null) state.putString("pendingSave", pendingSave.toString());
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != SAVE) return;
        selectingSave = false;
        Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) {
            setBusy(false);
            return;
        }
        pendingSave = uri;
        savePending();
    }

    private void savePending() {
        if (pendingSave == null || loading) return;
        Uri uri = pendingSave;
        if (!receiveState.complete) {
            // A recreated color session may still be replaying its stored frames.
            if (color && restoring) return;
            pendingSave = null;
            setBusy(false);
            toast("接收文件已不可用，请重新扫码");
            return;
        }
        pendingSave = null;
        long size = receiveState.total;
        if (color) {
            if (export.open(uri, size)) call("window.lightRelayWriteReceived()");
            else {
                setBusy(false);
                toast("无法打开保存位置");
            }
        } else readReceived(() -> {
            try (InputStream input = new FileInputStream(mono.inbox.payload);
                 OutputStream output = getContentResolver().openOutputStream(uri, "wt")) {
                if (output == null || Payloads.copy(input, output, size) != size) throw new IOException("文件保存失败");
            }
        }, "文件已保存");
    }

    private void copyText() {
        if (busy || !receiveState.complete || !receiveState.canCopy) return;
        if (color) call("window.lightRelayReceive('copy')");
        else {
            try {
                copyToClipboard(new String(Files.readAllBytes(mono.inbox.payload.toPath()), StandardCharsets.UTF_8));
            } catch (IOException e) { toast("无法读取文本"); }
        }
    }

    private void copyToClipboard(String value) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("光传", value));
        toast("已复制文本");
    }

    private void installReceived() {
        if (busy || !receiveState.complete || !receiveState.canInstall) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            new MaterialAlertDialogBuilder(this).setTitle("允许光传安装应用")
                .setMessage("在系统设置中开启权限后，返回并再次点击安装。")
                .setNegativeButton("取消", null)
                .setPositiveButton("打开设置", (dialog, which) -> {
                    Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                    try { startActivity(settings); }
                    catch (ActivityNotFoundException e) { toast("此设备无法打开安装来源设置"); }
                }).show();
            return;
        }
        if (color) {
            if (receiveState.total > Protocol.LIMIT || !export.stageInstall(receiveState.total,
                    receiveState.name.toLowerCase(Locale.ROOT).endsWith(".apks"))) {
                toast("无法准备接收的安装包");
                return;
            }
            setBusy(true);
            call("window.lightRelayWriteReceived()");
        } else {
            boolean split = mono.inbox.header().kind == Protocol.SPLIT;
            readReceived(() -> InstallResult.install(this, mono.inbox.payload, split), null);
        }
    }

    private interface ReceivedWork { void run() throws Exception; }

    private void readReceived(ReceivedWork work, String success) {
        setBusy(true);
        files.execute(() -> {
            String feedback = success;
            try { work.run(); }
            catch (Exception e) { feedback = e.getLocalizedMessage() == null ? "操作失败" : e.getLocalizedMessage(); }
            String message = feedback;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                setBusy(false);
                if (message != null) toast(message);
            });
        });
    }

    private void setBusy(boolean value) {
        busy = value;
        completingAction.setEnabled(value);
        renderReceive();
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    private void call(String js) {
        if (web != null) web.evaluateJavascript(js, null);
    }

    @Override protected void onPause() {
        resumed = false;
        if (receiving) pauseReceive();
        else call("if (window.lightRelayBackground) window.lightRelayBackground()");
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (web != null) web.onResume();
        call("if (window.lightRelayForeground) window.lightRelayForeground()");
        savePending();
        maybeAutoStart();
    }

    @Override protected void onDestroy() {
        export.cancel();
        files.shutdown();
        if (web != null) {
            web.removeJavascriptInterface("LightRelayAndroid");
            ((ViewGroup) web.getParent()).removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    private final class Export {
        private OutputStream destination;
        private long written, expected;

        @JavascriptInterface public void setSendFullscreen(boolean enabled) {
            runOnUiThread(() -> TransferActivity.this.setSendFullscreen(enabled));
        }

        private File installation;
        private boolean split;

        @JavascriptInterface public void receiveStatus(String json) {
            if (!receiving || !color || json == null || json.length() > 4096) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                try {
                    JSONObject update = new JSONObject(json);
                    ReceivePanel.State state = new ReceivePanel.State();
                    state.mode = update.optString("mode", "彩色");
                    state.error = update.optString("error");
                    state.name = update.optString("name");
                    state.active = update.optBoolean("active");
                    state.starting = update.optBoolean("starting");
                    state.paused = update.optBoolean("paused");
                    state.complete = update.optBoolean("complete");
                    state.canCopy = update.optBoolean("canCopy");
                    state.canInstall = update.optBoolean("canInstall");
                    state.progress = Math.max(0, Math.min(1000, update.optInt("progress")));
                    state.bytes = update.optLong("bytes");
                    state.total = update.optLong("total");
                    state.rate = update.optLong("rate");
                    state.eta = update.optLong("eta", -1);
                    restoring = update.optBoolean("restoring");
                    loading = restoring;
                    receiveChanged(state);
                    savePending();
                    maybeAutoStart();
                } catch (org.json.JSONException ignored) {}
            });
        }

        synchronized boolean open(Uri uri, long size) {
            if (destination != null || size < 0 || size > Protocol.LIMIT) return false;
            try {
                destination = getContentResolver().openOutputStream(uri, "wt");
                expected = size;
                written = 0;
                return destination != null;
            } catch (IOException | SecurityException e) {
                return false;
            }
        }

        synchronized boolean stageInstall(long size, boolean isSplit) {
            if (destination != null || size < 0 || size > Protocol.LIMIT) return false;
            try {
                installation = File.createTempFile("received-", isSplit ? ".apks" : ".apk", getCacheDir());
                destination = new FileOutputStream(installation);
                split = isSplit;
                expected = size;
                written = 0;
                return true;
            } catch (IOException e) {
                if (installation != null) installation.delete();
                installation = null;
                return false;
            }
        }

        @JavascriptInterface public synchronized boolean append(String encoded) {
            if (destination == null || encoded == null || encoded.length() > 88000) return false;
            try {
                byte[] data = Base64.decode(encoded, Base64.NO_WRAP);
                if (written + data.length > expected) throw new IOException();
                destination.write(data);
                written += data.length;
                return true;
            } catch (IllegalArgumentException | IOException e) {
                cancel();
                return false;
            }
        }

        @JavascriptInterface public synchronized boolean finish() {
            if (destination == null) return false;
            boolean success = written == expected;
            try { destination.close(); } catch (IOException e) { success = false; }
            destination = null;
            File staged = installation;
            installation = null;
            boolean isSplit = split;
            if (!success) {
                if (staged != null) staged.delete();
                return false;
            }
            runOnUiThread(() -> {
                if (isDestroyed()) {
                    if (staged != null) staged.delete();
                } else if (staged != null) {
                    readReceived(() -> {
                        try { InstallResult.install(TransferActivity.this, staged, isSplit); }
                        finally { staged.delete(); }
                    }, null);
                } else {
                    setBusy(false);
                    toast("文件已保存");
                }
            });
            return true;
        }

        synchronized void cancel() {
            if (destination != null) try { destination.close(); } catch (IOException ignored) {}
            destination = null;
            if (installation != null) installation.delete();
            installation = null;
        }

        @JavascriptInterface public void writeFailed() {
            cancel();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                setBusy(false);
                toast("写入文件失败，请重试");
            });
        }

        @JavascriptInterface public void previewText(String value) {
            if (!receiving || !color || value == null || value.length() > 4096) return;
            runOnUiThread(() -> {
                if (!isDestroyed() && receiveState.complete && receiveState.canCopy) {
                    receivePanel.setTextPreview(value);
                }
            });
        }

        @JavascriptInterface public void copyText(String value) {
            if (!receiving || value == null || value.length() > 256 * 1024) return;
            runOnUiThread(() -> { if (!isDestroyed()) copyToClipboard(value); });
        }
    }
}
