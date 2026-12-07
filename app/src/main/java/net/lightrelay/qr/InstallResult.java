package net.lightrelay.qr;

import android.app.PendingIntent;
import android.content.*;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;
import java.io.*;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.*;

public final class InstallResult extends BroadcastReceiver {
    static final int MAX_APK_ENTRIES = 128;
    static void install(Context context, File file, boolean split) throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        }
        int id = installer.createSession(params);
        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(id)) {
            if (split) writeSplits(session, file);
            else {
                try (InputStream input = new FileInputStream(file)) {
                    write(session, "base.apk", file.length(), input);
                }
            }
            Intent callback = new Intent(context, InstallResult.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent result = PendingIntent.getBroadcast(context, id, callback, flags);
            session.commit(result.getIntentSender());
            committed = true;
        } finally {
            if (!committed) installer.abandonSession(id);
        }
    }

    private static void writeSplits(PackageInstaller.Session session, File file) throws IOException {
        try (ZipFile zip = new ZipFile(file)) {
            if (zip.size() > MAX_APK_ENTRIES || zip.getEntry("base.apk") == null)
                throw new IOException("无效的分包 APK");
            long remaining = Protocol.LIMIT * 4;
            Set<String> names = new HashSet<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                long size = entry.getSize();
                if (!entry.getName().matches("(base|split_[0-9]+)\\.apk") || !names.add(entry.getName())
                    || size < 1 || size > remaining)
                    throw new IOException("无效的 APK 分包");
                try (InputStream input = zip.getInputStream(entry)) {
                    write(session, entry.getName(), size, input);
                }
                remaining -= size;
            }
        }
    }

    private static void write(PackageInstaller.Session session, String name, long size, InputStream input)
            throws IOException {
        try (OutputStream output = session.openWrite(name, 0, size)) {
            if (Payloads.copy(input, output, size) != size) throw new IOException("应用包不完整");
            session.fsync(output);
        }
    }

    @SuppressWarnings("deprecation")
    private static Intent confirmationIntent(Intent result) {
        if (Build.VERSION.SDK_INT >= 33) {
            return result.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        return result.getParcelableExtra(Intent.EXTRA_INTENT);
    }

    @Override public void onReceive(Context context, Intent result) {
        int status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = confirmationIntent(result);
            if (confirmation != null) {
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirmation);
                    return;
                } catch (ActivityNotFoundException | SecurityException ignored) {}
            }
            Toast.makeText(context, "无法打开系统安装确认页，请重试", Toast.LENGTH_LONG).show();
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, "安装完成", Toast.LENGTH_SHORT).show();
        } else {
            String detail = result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Toast.makeText(context, detail == null ? "安装未完成" : "安装未完成 · " + detail,
                Toast.LENGTH_LONG).show();
        }
    }
}
