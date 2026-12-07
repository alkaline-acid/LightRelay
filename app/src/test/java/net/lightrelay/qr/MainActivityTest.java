package net.lightrelay.qr;

import static org.junit.Assert.*;

import android.os.Bundle;
import android.webkit.WebView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.tabs.TabLayout;
import java.io.File;
import java.nio.file.Files;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowWebView;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public final class MainActivityTest {
    @Test public void switchesTabsAndPreservesColorChoice() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            View root = activity.findViewById(android.R.id.content);
            MaterialButtonToggleGroup modes = view(root, MaterialButtonToggleGroup.class);
            assertNotNull(modes);
            com.google.android.material.button.MaterialButton selected =
                (com.google.android.material.button.MaterialButton) modes.getChildAt(1);
            modes.check(selected.getId());
            int expected = com.google.android.material.color.MaterialColors.getColor(activity,
                com.google.android.material.R.attr.colorSecondaryContainer, "test");
            assertEquals(expected, selected.getBackgroundTintList().getColorForState(selected.getDrawableState(), 0));
            assertTrue(activity.getPreferences(0).getBoolean("send_color", false));
            assertEquals(2, modes.getChildCount());
            assertNull(label(root, "兼容彩色"));
            assertNull(label(root, "高速彩色"));
            assertEquals(0, view(root, com.google.android.material.appbar.MaterialToolbar.class).getMenu().size());
            TabLayout tabs = view(root, TabLayout.class);
            assertNotNull(tabs);
            tabs.getTabAt(1).select();
            assertNotNull(label(root, "启动相机"));
            view(root, TabLayout.class).getTabAt(0).select();
            MaterialButtonToggleGroup rebuilt = view(root, MaterialButtonToggleGroup.class);
            assertEquals(rebuilt.getChildAt(1).getId(), rebuilt.getCheckedButtonId());
        }
    }

    @Test @Config(qualifiers = "night")
    public void restoresPreparedFileInNightTheme() throws Exception {
        File file = File.createTempFile("send-", ".bin", RuntimeEnvironment.getApplication().getCacheDir());
        try {
            Files.write(file.toPath(), new byte[] {1, 2, 3});
            Protocol.Header header = new Protocol.Header(new UUID(18, 39), "样例.bin",
                Protocol.FILE, file.length(), Protocol.hash(file));
            Bundle state = new Bundle();
            state.putString("sendFile", file.getName());
            state.putByteArray("sendManifest", header.packet());
            try (ActivityController<MainActivity> controller =
                    Robolectric.buildActivity(MainActivity.class).setup(state)) {
                View root = controller.get().findViewById(android.R.id.content);
                TextView play = label(root, "开始播放");
                assertNotNull(play);
                assertTrue(play.isEnabled());
                assertNotEquals(0, play.getCurrentTextColor());
                play.performClick();
                TextView pause = label(root, "暂停播放");
                assertNotNull(pause);
                org.robolectric.shadows.ShadowLooper mainLoop = Shadows.shadowOf(android.os.Looper.getMainLooper());
                assertFalse(pause.isEnabled());
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (!pause.isEnabled() && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                    mainLoop.idle();
                }
                assertTrue(pause.isEnabled());
                Object frame = ReflectionHelpers.getField(controller.get(), "shownFrame");
                assertNotNull(frame);
                pause.performClick();
                assertNotNull(label(root, "继续播放"));
                assertEquals(View.VISIBLE, description(root, "传输二维码").getVisibility());
                mainLoop.idleFor(java.time.Duration.ofSeconds(1));
                assertSame(frame, ReflectionHelpers.getField(controller.get(), "shownFrame"));
                pause.performClick();
                assertEquals(View.VISIBLE, description(root, "传输二维码").getVisibility());
                assertNotNull(label(root, "暂停播放"));
                label(root, "结束播放").performClick();
                assertNotNull(label(root, "开始播放"));
            }
        } finally {
            file.delete();
        }
    }

    @Test public void retainsPreparedTransferIdentityAcrossReopen() throws Exception {
        android.app.Application context = RuntimeEnvironment.getApplication();
        Payloads staged = new Payloads(context, "resume.txt", Protocol.TEXT, stream -> stream.write(42));
        try {
            staged.remember(context);
            Payloads restored = Payloads.remembered(context);
            assertNotNull(restored);
            assertEquals(staged.header.id, restored.header.id);
            assertEquals(42, Files.readAllBytes(restored.file.toPath())[0]);
        } finally {
            staged.file.delete();
        }
    }

    @Test public void opensColorSenderAndReceiverFromMainActions() throws Exception {
        android.app.Application context = RuntimeEnvironment.getApplication();
        Payloads staged = new Payloads(context, "photo.png", Protocol.FILE, stream -> stream.write(42));
        try {
            staged.remember(context);
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = controller.get();
                View root = activity.findViewById(android.R.id.content);
                MaterialButtonToggleGroup send = view(root, MaterialButtonToggleGroup.class);
                send.check(send.getChildAt(1).getId());
                label(root, "开始播放").performClick();
                android.content.Intent playback = org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity();
                assertEquals(TransferActivity.class.getName(), playback.getComponent().getClassName());
                assertFalse(playback.getBooleanExtra("receiving", false));
                assertEquals("photo.png", Protocol.unpack(playback.getByteArrayExtra("manifest")).header().name);
                assertEquals(68, playback.getIntExtra("profile", 0));
                assertEquals(10, playback.getIntExtra("fps", 0));

                view(root, TabLayout.class).getTabAt(1).select();
                MaterialButtonToggleGroup receive = view(root, MaterialButtonToggleGroup.class);
                receive.check(receive.getChildAt(1).getId());
                label(root, "启动相机").performClick();
                android.content.Intent scanner = org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity();
                assertEquals(TransferActivity.class.getName(), scanner.getComponent().getClassName());
                assertTrue(scanner.getBooleanExtra("receiving", false));
                assertTrue(scanner.getBooleanExtra("color", false));

                receive = view(root, MaterialButtonToggleGroup.class);
                receive.check(receive.getChildAt(0).getId());
                label(root, "启动相机").performClick();
                android.content.Intent mono = Shadows.shadowOf(activity).getNextStartedActivity();
                assertEquals(TransferActivity.class.getName(), mono.getComponent().getClassName());
                assertTrue(mono.getBooleanExtra("receiving", false));
                assertFalse(mono.getBooleanExtra("color", true));
            }
        } finally {
            staged.file.delete();
        }
    }

    @Test public void backExitsColorFullscreenWithoutClosingSender() throws Exception {
        android.app.Application context = RuntimeEnvironment.getApplication();
        Payloads staged = new Payloads(context, "frame.bin", Protocol.FILE, stream -> stream.write(42));
        try (ActivityController<TransferActivity> controller = Robolectric.buildActivity(TransferActivity.class,
                TransferActivity.send(context, TransferActivity.Profile.B, 15, staged)).setup()) {
            TransferActivity activity = controller.get();
            View root = activity.findViewById(android.R.id.content);
            View toolbar = view(root, com.google.android.material.appbar.MaterialToolbar.class);
            ShadowWebView web = Shadows.shadowOf(view(root, WebView.class));
            ReflectionHelpers.callInstanceMethod(web.getJavascriptInterface("LightRelayAndroid"),
                "setSendFullscreen", ReflectionHelpers.ClassParameter.from(boolean.class, true));
            assertEquals(View.GONE, toolbar.getVisibility());
            assertEquals("window.lightRelaySetFullscreen(true)", web.getLastEvaluatedJavascript());
            activity.getOnBackPressedDispatcher().onBackPressed();
            assertFalse(activity.isFinishing());
            assertEquals(View.VISIBLE, toolbar.getVisibility());
            assertEquals("window.lightRelaySetFullscreen(false)", web.getLastEvaluatedJavascript());
        } finally {
            staged.file.delete();
        }
    }

    @Test @Config(qualifiers = "night")
    public void bothReceiveModesUseTheSameNativeControlsAndConfirmClear() {
        for (boolean color : new boolean[] { false, true }) {
            try (ActivityController<TransferActivity> controller = Robolectric.buildActivity(TransferActivity.class,
                    TransferActivity.receive(RuntimeEnvironment.getApplication(), color)).setup(new Bundle())) {
                View root = controller.get().findViewById(android.R.id.content);
                assertNotNull(view(root, ReceivePanel.class));
                assertNotNull(label(root, "启动相机"));
                assertNotNull(label(root, "切换镜头"));
                assertNotNull(label(root, "重置取景"));
                assertNotNull(label(root, "接收进度 · 0%"));

                ShadowWebView web = color ? Shadows.shadowOf(view(root, WebView.class)) : null;
                if (color) {
                    Object bridge = web.getJavascriptInterface("LightRelayAndroid");
                    ReflectionHelpers.callInstanceMethod(bridge, "receiveStatus",
                        ReflectionHelpers.ClassParameter.from(String.class, "{\"mode\":\"彩色\"}"));
                }
                TextView clear = label(root, "清空接收进度");
                assertTrue(clear.isEnabled());
                clear.performClick();
                androidx.appcompat.app.AlertDialog dialog =
                    (androidx.appcompat.app.AlertDialog) ShadowDialog.getLatestDialog();
                assertTrue(dialog.isShowing());
                dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick();
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                if (color) {
                    assertNotEquals("window.lightRelayReceive('clear')", web.getLastEvaluatedJavascript());
                }

                clear.performClick();
                dialog = (androidx.appcompat.app.AlertDialog) ShadowDialog.getLatestDialog();
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                if (color) assertEquals("window.lightRelayReceive('clear')", web.getLastEvaluatedJavascript());
            }
        }
    }

    @Test public void monoReceiverReopensPartialTransferAndShowsCompletedFile() throws Exception {
        LightRelayApp app = (LightRelayApp) RuntimeEnvironment.getApplication();
        Inbox inbox = app.inbox();
        inbox.clear();
        byte[] data = new byte[Protocol.CHUNK + 1];
        java.util.Arrays.fill(data, (byte) 'x');
        UUID id = new UUID(18, 51);
        Protocol.Header header = new Protocol.Header(id, "note.txt", Protocol.TEXT, data.length,
            java.security.MessageDigest.getInstance("SHA-256").digest(data));
        try {
            inbox.accept(Protocol.unpack(header.packet()));
            inbox.accept(Protocol.unpack(Protocol.pack(id, 0, java.util.Arrays.copyOf(data, Protocol.CHUNK))));
            inbox.pause();
            try (ActivityController<TransferActivity> controller = Robolectric.buildActivity(TransferActivity.class,
                    TransferActivity.receive(app, false)).setup(new Bundle())) {
                View root = controller.get().findViewById(android.R.id.content);
                assertNotNull(label(root, "接收进度 · 50%"));
                assertNotNull(label(root, "继续扫码"));
            }
            inbox.accept(Protocol.unpack(Protocol.pack(id, 1, new byte[] {'x'})));
            assertTrue(inbox.verified());
            try (ActivityController<TransferActivity> controller = Robolectric.buildActivity(TransferActivity.class,
                    TransferActivity.receive(app, false)).setup(new Bundle())) {
                View root = controller.get().findViewById(android.R.id.content);
                assertNotNull(label(root, "接收进度 · 100%"));
                assertEquals(View.VISIBLE, label(root, "另存到手机").getVisibility());
                assertEquals(View.VISIBLE, label(root, "复制文本").getVisibility());
                assertEquals(View.VISIBLE, label(root, new String(data, java.nio.charset.StandardCharsets.UTF_8))
                    .getVisibility());
                label(root, "清空接收进度").performClick();
                androidx.appcompat.app.AlertDialog dialog =
                    (androidx.appcompat.app.AlertDialog) ShadowDialog.getLatestDialog();
                dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                assertNull(inbox.header());
                assertNotNull(label(root, "接收进度 · 0%"));
            }
        } finally {
            inbox.clear();
        }
    }

    private static View description(View root, String expected) {
        if (expected.equals(root.getContentDescription())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = description(group.getChildAt(i), expected);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static TextView label(View root, String text) {
        if (root instanceof TextView && text.contentEquals(((TextView) root).getText())) {
            return (TextView) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView match = label(group.getChildAt(i), text);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static <T extends View> T view(View root, Class<T> type) {
        if (type.isInstance(root)) return type.cast(root);
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                T match = view(group.getChildAt(i), type);
                if (match != null) return match;
            }
        }
        return null;
    }
}
