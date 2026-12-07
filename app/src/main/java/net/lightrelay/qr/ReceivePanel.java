package net.lightrelay.qr;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import com.google.android.material.R;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textview.MaterialTextView;
import java.util.Locale;

@SuppressLint("ViewConstructor")
final class ReceivePanel extends ScrollView {
    interface Actions {
        void toggleCamera();
        void flipCamera();
        void resetView();
        void clear();
        void save();
        void copy();
        void install();
    }

    static final class State {
        boolean active, starting, paused, complete, canCopy, canInstall;
        int progress;
        String name = "", mode = "", error = "";
        long bytes, total, rate, eta = -1;
    }

    private final MaterialButton scan, flip, reset, clear, save, copy, install;
    private final MaterialTextView hint, progressTitle, details, status, textPreview;
    private final LinearProgressIndicator progress;

    ReceivePanel(Context context, View preview, Actions actions) {
        super(context);
        setFillViewport(true);
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(8), dp(16), dp(24));
        addView(content, new LayoutParams(-1, -2));

        MaterialCardView cameraCard = card();
        cameraCard.setCardBackgroundColor(0xff000000);
        FrameLayout finder = new FrameLayout(context);
        cameraCard.addView(finder, new FrameLayout.LayoutParams(-1, -1));
        finder.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        hint = text("将二维码放在取景框中央", R.style.TextAppearance_Material3_BodyMedium);
        hint.setTextColor(0xffeeeeee);
        hint.setGravity(Gravity.CENTER);
        hint.setBackgroundColor(0xff000000);
        finder.addView(hint, new FrameLayout.LayoutParams(-1, -1));
        int displayHeight = getResources().getDisplayMetrics().heightPixels;
        content.addView(cameraCard, new LinearLayout.LayoutParams(-1, Math.min(dp(360),
            Math.max(dp(180), displayHeight * 45 / 100))));

        scan = button("启动相机", 0, actions::toggleCamera);
        clear = button("清空接收进度", 2, actions::clear);
        addButtons(content, scan, clear);
        flip = button("切换镜头", 1, actions::flipCamera);
        reset = button("重置取景", 1, actions::resetView);
        addButtons(content, flip, reset);

        MaterialCardView statsCard = card();
        LinearLayout.LayoutParams cardLayout = new LinearLayout.LayoutParams(-1, -2);
        cardLayout.topMargin = dp(8);
        content.addView(statsCard, cardLayout);
        LinearLayout stats = new LinearLayout(context);
        stats.setOrientation(LinearLayout.VERTICAL);
        stats.setPadding(dp(16), dp(12), dp(16), dp(12));
        statsCard.addView(stats);
        progressTitle = text("", R.style.TextAppearance_Material3_TitleMedium);
        stats.addView(progressTitle);
        progress = new LinearProgressIndicator(context);
        progress.setMax(1000);
        addRow(stats, progress);
        details = text("", R.style.TextAppearance_Material3_BodySmall);
        addRow(stats, details);
        status = text("", R.style.TextAppearance_Material3_BodyMedium);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addRow(stats, status);
        textPreview = text("", R.style.TextAppearance_Material3_BodyMedium);
        textPreview.setMaxLines(5);
        textPreview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        textPreview.setTextIsSelectable(true);
        addRow(stats, textPreview);
        save = button("另存到手机", 0, actions::save);
        copy = button("复制文本", 1, actions::copy);
        install = button("安装应用", 1, actions::install);
        addRow(stats, save);
        addRow(stats, copy);
        addRow(stats, install);
    }

    void render(State state, boolean loading, boolean busy) {
        hint.setVisibility(state.active ? View.GONE : View.VISIBLE);
        hint.setText(state.complete ? "接收完成" : state.starting || loading ? "正在准备接收…" :
            "将二维码放在取景框中央");
        scan.setText(state.active || state.starting ? "暂停扫码" :
            state.paused || state.progress > 0 || state.total > 0 ? "继续扫码" : "启动相机");
        scan.setEnabled(!loading && !busy && !state.complete);
        flip.setEnabled(!loading && state.active && !state.complete);
        reset.setEnabled(!loading && state.active && !state.complete);
        clear.setEnabled(!loading && !busy);
        progressTitle.setText(getContext().getString(net.lightrelay.qr.R.string.receive_progress, Math.round(state.progress / 10f)));
        progress.setProgressCompat(state.progress, false);
        String rate = state.rate > 0 ? size(state.rate) + "/s" : "—";
        String eta = state.eta >= 0 ? getContext().getString(net.lightrelay.qr.R.string.receive_seconds, state.eta) : "—";
        details.setText(getContext().getString(net.lightrelay.qr.R.string.receive_stats, state.mode, rate, eta));
        String file = state.total > 0 ? size(state.bytes) + " / " + size(state.total) : "";
        if (!state.name.isEmpty()) file = state.name + (file.isEmpty() ? "" : " · " + file);
        String phase = busy ? "正在处理文件…" : state.complete ? "接收完成" : state.active ? "正在扫码" : state.starting || loading
            ? "正在准备接收…" : state.paused || state.progress > 0 || state.total > 0 ? "已暂停" : "等待发送端";
        String label = !state.error.isEmpty() ? state.error : file.isEmpty() ? phase : phase + "\n" + file;
        if (!label.contentEquals(status.getText())) status.setText(label);
        if (!state.complete) setTextPreview("");
        showResult(save, state.complete, busy);
        showResult(copy, state.complete && state.canCopy, busy);
        showResult(install, state.complete && state.canInstall, busy);
    }

    void setTextPreview(String value) {
        if (!value.contentEquals(textPreview.getText())) textPreview.setText(value);
        textPreview.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void showResult(MaterialButton button, boolean visible, boolean busy) {
        button.setVisibility(visible ? View.VISIBLE : View.GONE);
        button.setEnabled(!busy);
    }

    private MaterialCardView card() {
        MaterialCardView card = new MaterialCardView(getContext());
        card.setCardElevation(0);
        card.setStrokeWidth(0);
        card.setRadius(dp(24));
        card.setClipToOutline(true);
        card.setCardBackgroundColor(MaterialColors.getColor(card, R.attr.colorSurfaceContainer));
        return card;
    }

    private MaterialTextView text(String value, int appearance) {
        MaterialTextView text = new MaterialTextView(getContext());
        text.setTextAppearance(appearance);
        text.setText(value);
        return text;
    }

    private MaterialButton button(String label, int style, Runnable action) {
        Context context = getContext();
        if (style == 1) context = new ContextThemeWrapper(context, net.lightrelay.qr.R.style.LightRelayTonal);
        if (style == 2) context = new ContextThemeWrapper(context, net.lightrelay.qr.R.style.LightRelayOutlined);
        MaterialButton button = new MaterialButton(context);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setMinWidth(0);
        button.setPaddingRelative(dp(8), button.getPaddingTop(), dp(8), button.getPaddingBottom());
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void addRow(LinearLayout column, View view) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        column.addView(view, params);
    }

    private void addButtons(LinearLayout column, MaterialButton first, MaterialButton second) {
        LinearLayout row = new LinearLayout(getContext());
        row.addView(first, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -2, 1);
        right.leftMargin = dp(8);
        row.addView(second, right);
        addRow(column, row);
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0));
    }
}
