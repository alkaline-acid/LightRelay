package net.lightrelay.qr;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.content.pm.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import com.google.android.material.R;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.tabs.TabLayout;
import com.google.android.material.textview.MaterialTextView;
import android.widget.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.Collator;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends androidx.appcompat.app.AppCompatActivity {
    private enum TextRole { TITLE, BODY, DETAIL }
    private static final int FILE = 11, MEDIA = 12, FOLDER = 13;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService files = Executors.newSingleThreadExecutor();
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final Runnable tick = this::nextFrame;

    private LinearLayout root, content;
    private TextView sendInfo, frameStatus, speedLabel, modeHint, colorProfileButton;
    private MaterialButton playButton;
    private TextView pauseButton;
    private QrView codeView;
    private Payloads payload;
    private Playback playback;
    private boolean receiving, resumed, playing, playbackPaused, frameInFlight, busy;
    private boolean colorSend, colorReceive;
    private TransferActivity.Profile colorProfile;
    private Playback.Frame readyFrame, shownFrame;
    private long displayAt;
    private boolean closed;
    private int fps, playGeneration;
    private float normalBrightness;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        EdgeToEdge.enable(this);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (playing) endPlayback();
                else if (receiving) switchTab(false);
                else finish();
            }
        });
        normalBrightness = getWindow().getAttributes().screenBrightness;
        payload = Payloads.remembered(this);
        if (payload == null && state != null) {
            payload = Payloads.restore(this, state.getString("sendFile"), state.getByteArray("sendManifest"));
        }
        String previous = getPreferences(0).getString("mode", "");
        colorSend = getPreferences(0).getBoolean("send_color",
            "COLOR".equals(previous) || "FAST".equals(previous)
                || (previous.isEmpty() && getPreferences(0).getBoolean("color", false)));
        colorReceive = getPreferences(0).getBoolean("receive_color", colorSend);
        colorProfile = TransferActivity.Profile.fromCode(getPreferences(0).getInt("cimbar_profile", 68));
        fps = fpsFor(colorSend);
        receiving = state != null && state.getBoolean("receiving");
        showScreen();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("receiving", receiving);
        if (payload != null) {
            state.putString("sendFile", payload.file.getName());
            state.putByteArray("sendManifest", payload.header.packet());
        }
    }

    private void showScreen() {
        root = column();
        root.setBackgroundColor(themeColor(R.attr.colorSurface));
        setContentView(root);
        applyInsets(root, 0, 0);

        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle(net.lightrelay.qr.R.string.app_name);
        toolbar.setTitleTextColor(themeColor(R.attr.colorOnSurface));
        toolbar.setMinimumHeight(dp(64));
        root.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));

        TabLayout tabs = new TabLayout(this);
        tabs.setTabMode(TabLayout.MODE_FIXED);
        tabs.addTab(tabs.newTab().setText("发送"), !receiving);
        tabs.addTab(tabs.newTab().setText("接收"), receiving);
        tabs.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override public void onTabSelected(TabLayout.Tab tab) { switchTab(tab.getPosition() == 1); }
            @Override public void onTabUnselected(TabLayout.Tab tab) {}
            @Override public void onTabReselected(TabLayout.Tab tab) {}
        });
        root.addView(tabs);

        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setPadding(dp(16), dp(16), dp(16), dp(24));
        content = column();
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        if (receiving) showReceive();
        else showSend();
    }

    private void switchTab(boolean toReceive) {
        if (receiving == toReceive) return;
        stopPlayback();
        receiving = toReceive;
        showScreen();
    }

    private void showSend() {
        LinearLayout sources = card(content, 0);
        sources.addView(text("选择发送内容", TextRole.TITLE));
        LinearLayout first = row();
        item(first, button("文件", false, () -> pick(FILE)), 0);
        item(first, button("媒体", false, () -> pick(MEDIA)), 8);
        item(first, button("剪贴板", false, this::clipboard), 8);
        add(sources, first, 12);
        LinearLayout second = row();
        item(second, button("文件夹", false, () -> pick(FOLDER)), 0);
        item(second, button("应用", false, this::chooseApp), 8);
        add(sources, second, 4);

        LinearLayout settings = card(content, 12);
        settings.addView(text("二维码模式", TextRole.TITLE));
        add(settings, modeButtons(colorSend, next -> {
            colorSend = next;
            fps = fpsFor(next);
            getPreferences(0).edit().putBoolean("send_color", next).apply();
            updateSend();
        }), 12);
        modeHint = text("", TextRole.DETAIL);
        add(settings, modeHint, 6);
        colorProfileButton = button("", false, this::chooseColorProfile);
        add(settings, colorProfileButton, 8);
        speedLabel = button("", false, this::speedDialog);
        add(settings, speedLabel, 8);

        LinearLayout transfer = card(content, 12);
        sendInfo = text("", TextRole.BODY);
        transfer.addView(sendInfo);
        playButton = button("开始播放", true, this::startPlayback);
        add(transfer, playButton, 12);
        updateSend();
    }

    private MaterialButtonToggleGroup modeButtons(boolean selectedColor, java.util.function.Consumer<Boolean> changed) {
        MaterialButtonToggleGroup group = new MaterialButtonToggleGroup(this);
        group.setSingleSelection(true);
        group.setSelectionRequired(true);
        MaterialButton mono = segment("黑白");
        MaterialButton color = segment("彩色");
        group.addView(mono, new LinearLayout.LayoutParams(0, -2, 1));
        group.addView(color, new LinearLayout.LayoutParams(0, -2, 1));
        group.check(selectedColor ? color.getId() : mono.getId());
        group.addOnButtonCheckedListener((view, id, checked) -> {
            if (checked) changed.accept(id == color.getId());
        });
        return group;
    }

    private void chooseColorProfile() {
        TransferActivity.Profile[] profiles = TransferActivity.Profile.values();
        String[] labels = new String[profiles.length];
        for (int i = 0; i < labels.length; i++) labels[i] = profiles[i].label;
        new MaterialAlertDialogBuilder(this).setTitle("彩色码型")
            .setSingleChoiceItems(labels, colorProfile.ordinal(), (dialog, index) -> {
                colorProfile = profiles[index];
                getPreferences(0).edit().putInt("cimbar_profile", colorProfile.code).apply();
                dialog.dismiss();
                updateSend();
            }).setNegativeButton("取消", null).show();
    }

    private int fpsFor(boolean color) {
        return getPreferences(0).getInt(color ? "fps_cimbar" : "fps_MONO", color ? 10 : 5);
    }

    private void speedDialog() {
        int[] speeds = colorSend ? new int[] {5, 8, 10, 12, 15, 18, 20} : new int[] {2, 3, 5, 8, 10, 12, 15, 18};
        String[] labels = new String[speeds.length];
        int checked = 0;
        for (int i = 0; i < speeds.length; i++) {
            labels[i] = speeds[i] + " 帧/秒";
            if (fps == speeds[i]) checked = i;
        }
        new MaterialAlertDialogBuilder(this).setTitle("播放速度").setSingleChoiceItems(labels, checked, (dialog, index) -> {
            fps = speeds[index];
            getPreferences(0).edit().putInt(colorSend ? "fps_cimbar" : "fps_MONO", fps).apply();
            dialog.dismiss();
            if (playing) showFrameStatus();
            else if (!receiving) updateSend();
        }).setNegativeButton("取消", null).show();
    }

    private void updateSend() {
        speedLabel.setText(getString(net.lightrelay.qr.R.string.send_speed, fps));
        colorProfileButton.setVisibility(colorSend ? View.VISIBLE : View.GONE);
        colorProfileButton.setText("彩色码型 · " + colorProfile.label);
        modeHint.setText(colorSend ? "CIMBAR 彩色条码，喷泉码可在漏扫时逐步补齐数据。"
            : "标准二维码，适合较旧的设备和光线较差的环境。");
        if (busy) sendInfo.setText("正在准备文件…");
        else if (payload == null) sendInfo.setText("待发送 · 请先选择内容");
        else if (colorSend) sendInfo.setText(getString(net.lightrelay.qr.R.string.ready_file,
            payload.header.name, size(payload.header.size)));
        else {
            long frames = Playback.loopFrames(payload.header.count, Playback.Mode.MONO);
            sendInfo.setText(getString(net.lightrelay.qr.R.string.send_summary, payload.header.name,
                size(payload.header.size), duration((frames + fps - 1) / fps)));
        }
        playButton.setEnabled(!busy && payload != null);
    }

    private void pick(int type) {
        if (busy) return;
        Intent intent;
        if (type == FOLDER) intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        else {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*");
            intent.addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            if (type == MEDIA) intent.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[] {"image/*", "video/*", "audio/*"});
        }
        try { startActivityForResult(intent, type); }
        catch (ActivityNotFoundException e) { toast("未找到系统文件选择器"); }
    }

    private void clipboard() {
        if (busy) return;
        ClipboardManager manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        ClipData clip = manager.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            toast("剪贴板为空");
            return;
        }
        ArrayList<Uri> uris = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            Uri uri = item.getUri();
            if (uri != null && "content".equals(uri.getScheme())) uris.add(uri);
            if (item.getText() != null) {
                if (text.length() > 0) text.append('\n');
                text.append(item.getText());
            }
        }
        if (!uris.isEmpty()) prepare(() -> Payloads.documents(this, uris));
        else if (text.length() > 0) {
            prepare(() -> new Payloads(this, "剪贴板.txt", Protocol.TEXT,
                output -> output.write(text.toString().getBytes(StandardCharsets.UTF_8))));
        } else toast("剪贴板中没有可发送的文本或文件");
    }

    private void chooseApp() {
        if (busy) return;
        PackageManager pm = getPackageManager();
        Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, ApplicationInfo> apps = new HashMap<>();
        for (ResolveInfo item : pm.queryIntentActivities(launch, 0)) {
            ApplicationInfo info = item.activityInfo.applicationInfo;
            apps.put(info.packageName, info);
        }
        List<ApplicationInfo> sorted = new ArrayList<>(apps.values());
        Collator collation = Collator.getInstance();
        sorted.sort((a, b) -> {
            int cmp = collation.compare(a.loadLabel(pm).toString(), b.loadLabel(pm).toString());
            return cmp == 0 ? a.packageName.compareTo(b.packageName) : cmp;
        });
        if (sorted.isEmpty()) { toast("未找到桌面应用"); return; }
        String[] labels = new String[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) labels[i] = sorted.get(i).loadLabel(pm)
            + "\n" + sorted.get(i).packageName;
        new MaterialAlertDialogBuilder(this).setTitle("选择已安装应用")
            .setItems(labels, (dialog, index) -> prepare(() -> Payloads.application(this, sorted.get(index))))
            .setNegativeButton("取消", null).show();
    }

    private interface Preparation { Payloads run() throws Exception; }

    private void prepare(Preparation preparation) {
        if (busy) return;
        busy = true;
        if (!receiving) updateSend();
        files.execute(() -> {
            try {
                Payloads next = preparation.run();
                try { next.remember(this); }
                catch (IOException e) { next.file.delete(); throw e; }
                ui.post(() -> {
                    if (closed) return;
                    if (payload != null && !payload.file.equals(next.file)) payload.file.delete();
                    payload = next;
                    busy = false;
                    if (!receiving) updateSend();
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (closed) return;
                    busy = false;
                    if (!receiving) updateSend();
                    toast(message(error, "无法准备文件"));
                });
            }
        });
    }

    private void startPlayback() {
        if (payload == null || busy || playing) return;
        if (colorSend) {
            if (payload.header.size > TransferActivity.CIMBAR_SAFE_FILE_LIMIT) {
                toast("彩色单文件上限为 31 MiB。可切换黑白模式发送。");
                return;
            }
            startActivity(TransferActivity.send(this, colorProfile, fps, payload));
            return;
        }
        try {
            playback = new Playback(payload.file, payload.header, Playback.Mode.MONO);
        } catch (IOException e) {
            toast(message(e, "无法读取待发送文件"));
            return;
        }
        playing = true;
        playbackPaused = false;
        displayAt = 0;
        ++playGeneration;
        LinearLayout player = column();
        player.setBackgroundColor(themeColor(R.attr.colorSurface));
        setContentView(player);
        applyInsets(player, 16, 12);
        TextView heading = text(payload.header.name, TextRole.TITLE);
        heading.setMaxLines(2);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        add(player, heading, 8);
        frameStatus = text("正在生成二维码", TextRole.DETAIL);
        add(player, frameStatus, 6);
        codeView = new QrView();
        codeView.setContentDescription("传输二维码");
        LinearLayout.LayoutParams qr = new LinearLayout.LayoutParams(-1, 0, 1);
        qr.topMargin = dp(12);
        player.addView(codeView, qr);
        add(player, text("接收端校验通过后即可停止播放。", TextRole.DETAIL), 8);
        LinearLayout controls = row();
        item(controls, button("播放速度", false, this::speedDialog), 0);
        item(controls, button("结束播放", false, this::endPlayback), 8);
        add(player, controls, 8);
        pauseButton = button("暂停播放", true, this::togglePlaybackPause);
        pauseButton.setEnabled(false);
        add(player, pauseButton, 6);
        setScreenAwake(true, true);
        ui.post(tick);
    }

    private void nextFrame() {
        if (!playing || !resumed || playbackPaused) return;
        if (readyFrame != null) {
            long now = SystemClock.uptimeMillis();
            if (now < displayAt) {
                ui.removeCallbacks(tick);
                ui.postAtTime(tick, displayAt);
                return;
            }
            shownFrame = readyFrame;
            readyFrame = null;
            codeView.show(shownFrame.pixels);
            pauseButton.setEnabled(true);
            showFrameStatus();
            displayAt = now + 1000 / fps;
        }
        if (frameInFlight) return;
        frameInFlight = true;
        int generation = playGeneration;
        Playback current = playback;
        sender.execute(() -> {
            try {
                Playback.Frame frame = current.next();
                ui.post(() -> {
                    if (!playing || generation != playGeneration) return;
                    frameInFlight = false;
                    readyFrame = frame;
                    nextFrame();
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (generation != playGeneration) return;
                    endPlayback();
                    toast(message(error, "二维码生成失败"));
                });
            }
        });
    }

    private void togglePlaybackPause() {
        playbackPaused = !playbackPaused;
        pauseButton.setText(playbackPaused ? "继续播放" : "暂停播放");
        ui.removeCallbacks(tick);
        showFrameStatus();
        setScreenAwake(true, true);
        if (!playbackPaused) {
            displayAt = 0;
            nextFrame();
        }
    }

    private void showFrameStatus() {
        int number = shownFrame == null ? 0 : shownFrame.number;
        int total = Playback.loopFrames(payload.header.count, Playback.Mode.MONO);
        frameStatus.setText(getString(net.lightrelay.qr.R.string.playback_position,
            playbackPaused ? "已暂停" : "黑白", fps, number, total));
    }

    private void stopPlayback() {
        if (!playing) return;
        playing = false;
        playbackPaused = false;
        frameInFlight = false;
        readyFrame = null;
        shownFrame = null;
        ++playGeneration;
        ui.removeCallbacks(tick);
        Playback old = playback;
        playback = null;
        sender.execute(() -> {
            try { old.close(); } catch (IOException ignored) {}
        });
        setScreenAwake(false, false);
    }

    private void endPlayback() {
        stopPlayback();
        showScreen();
    }

    private void showReceive() {
        LinearLayout settings = card(content, 0);
        settings.addView(text("接收模式", TextRole.TITLE));
        add(settings, modeButtons(colorReceive, next -> {
            colorReceive = next;
            getPreferences(0).edit().putBoolean("receive_color", next).apply();
            showScreen();
        }), 12);
        add(settings, button("启动相机", true, () -> startActivity(TransferActivity.receive(this, colorReceive))), 12);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        if (request == FOLDER && data.getData() != null) {
            prepare(() -> Payloads.directory(this, data.getData()));
        } else if (request == FILE || request == MEDIA) {
            Set<Uri> uris = new LinkedHashSet<>();
            if (data.getData() != null) uris.add(data.getData());
            ClipData clip = data.getClipData();
            if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
            if (!uris.isEmpty()) prepare(() -> Payloads.documents(this, new ArrayList<>(uris)));
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (playing) {
            setScreenAwake(true, true);
            if (!playbackPaused) {
                displayAt = 0;
                ui.post(tick);
            }
        }
    }

    @Override protected void onPause() {
        resumed = false;
        ui.removeCallbacks(tick);
        setScreenAwake(false, false);
        super.onPause();
    }

    @Override protected void onDestroy() {
        closed = true;
        stopPlayback();
        sender.shutdown();
        files.shutdownNow();
        super.onDestroy();
    }

    private void setScreenAwake(boolean keep, boolean bright) {
        Window window = getWindow();
        if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams attrs = window.getAttributes();
        attrs.screenBrightness = bright ? 1f : normalBrightness;
        window.setAttributes(attrs);
    }

    private LinearLayout card(LinearLayout parent, int top) {
        MaterialCardView frame = new MaterialCardView(this);
        frame.setCardBackgroundColor(themeColor(R.attr.colorSurfaceContainer));
        frame.setCardElevation(0);
        frame.setStrokeWidth(0);
        frame.setRadius(dp(24));
        LinearLayout card = column();
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        frame.addView(card, new FrameLayout.LayoutParams(-1, -2));
        int width = getResources().getDisplayMetrics().widthPixels;
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(Math.max(1, Math.min(width - dp(32), dp(560))), -2);
        params.topMargin = dp(top);
        parent.addView(frame, params);
        return card;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }
    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }
    private void item(LinearLayout layout, View view, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.leftMargin = dp(margin);
        layout.addView(view, params);
    }
    private void add(LinearLayout layout, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        layout.addView(view, params);
    }
    private TextView text(String value, TextRole role) {
        MaterialTextView view = new MaterialTextView(this);
        view.setText(value);
        int style = role == TextRole.TITLE ? R.style.TextAppearance_Material3_TitleLarge
            : role == TextRole.DETAIL ? R.style.TextAppearance_Material3_BodySmall : R.style.TextAppearance_Material3_BodyLarge;
        view.setTextAppearance(style);
        view.setTextColor(themeColor(role == TextRole.DETAIL ? R.attr.colorOnSurfaceVariant : R.attr.colorOnSurface));
        return view;
    }

    private MaterialButton button(String label, boolean active, Runnable action) {
        MaterialButton view = styledButton(active ? this
            : new ContextThemeWrapper(this, net.lightrelay.qr.R.style.LightRelayTonal));
        view.setText(label);
        view.setOnClickListener(v -> action.run());
        return view;
    }

    private MaterialButton segment(String label) {
        MaterialButton view = styledButton(new ContextThemeWrapper(this, net.lightrelay.qr.R.style.LightRelayTonal));
        int[][] states = {{android.R.attr.state_checked}, {}};
        view.setBackgroundTintList(new ColorStateList(states, new int[] {
            themeColor(R.attr.colorSecondaryContainer), themeColor(R.attr.colorSurfaceContainerHigh)
        }));
        view.setTextColor(new ColorStateList(states, new int[] {
            themeColor(R.attr.colorOnSecondaryContainer), themeColor(R.attr.colorOnSurfaceVariant)
        }));
        view.setRippleColor(ColorStateList.valueOf(
            androidx.core.graphics.ColorUtils.setAlphaComponent(themeColor(R.attr.colorOnSurface), 28)));
        view.setId(View.generateViewId());
        view.setText(label);
        return view;
    }

    private MaterialButton styledButton(Context context) {
        MaterialButton view = new MaterialButton(context);
        view.setAllCaps(false);
        view.setMinimumHeight(dp(48));
        view.setMinHeight(dp(48));
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setPaddingRelative(dp(6), view.getPaddingTop(), dp(6), view.getPaddingBottom());
        return view;
    }

    private int themeColor(int attr) {
        return MaterialColors.getColor(this, attr, "LightRelay");
    }

    private void applyInsets(View view, int side, int vertical) {
        ViewCompat.setOnApplyWindowInsetsListener(view, (target, insets) -> {
            Insets safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            target.setPadding(dp(side) + safe.left, dp(vertical) + safe.top, dp(side) + safe.right,
                dp(vertical) + safe.bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(view);
    }

    private int dp(int value) { return Math.round(getResources().getDisplayMetrics().density * value); }
    private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }
    private static String message(Exception error, String fallback) {
        return error.getLocalizedMessage() == null ? fallback : error.getLocalizedMessage();
    }
    private static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0));
    }
    private static String duration(long seconds) {
        if (seconds < 60) return seconds + " 秒";
        if (seconds < 3600) return (seconds + 59) / 60 + " 分钟";
        return String.format(Locale.ROOT, "%.1f 小时", seconds / 3600.0);
    }
    private final class QrView extends View {
        private final Rect destination = new Rect();
        private final Paint paint = new Paint();
        private Bitmap bitmap;

        QrView() {
            super(MainActivity.this);
            paint.setFilterBitmap(false);
        }

        void show(Optical.Pixels pixels) {
            bitmap = Bitmap.createBitmap(pixels.argb, pixels.size, pixels.size, Bitmap.Config.ARGB_8888);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (bitmap == null) return;
            int side = Math.min(getWidth(), getHeight());
            int modules = bitmap.getWidth();
            if (side >= modules) side = side / modules * modules;
            int left = (getWidth() - side) / 2;
            int top = (getHeight() - side) / 2;
            destination.set(left, top, left + side, top + side);
            canvas.drawBitmap(bitmap, null, destination, paint);
        }
    }

}
