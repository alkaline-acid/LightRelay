package net.lightrelay.qr;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.content.SharedPreferences;

import java.io.*;
import java.util.*;
import java.util.zip.*;

final class Payloads {
    private static final long PACKAGE_INPUT_LIMIT = Protocol.LIMIT * 4;
    final File file;
    final Protocol.Header header;

    interface Writer { void write(OutputStream output) throws IOException; }

    Payloads(Context context, String name, int kind, Writer writer) throws IOException {
        file = File.createTempFile("send-", ".bin", outbox(context));
        boolean done = false;
        try {
            try (FileOutputStream stream = new FileOutputStream(file);
                 OutputStream output = new BoundedOutput(new BufferedOutputStream(stream))) {
                // ZIP providers close their wrapper when finished, so let this scope own the file descriptor.
                writer.write(new FilterOutputStream(output) {
                    @Override public void close() throws IOException { flush(); }
                    @Override public void write(byte[] bytes, int offset, int count) throws IOException {
                        out.write(bytes, offset, count);
                    }
                });
                output.flush();
                stream.getFD().sync();
            }
            header = new Protocol.Header(UUID.randomUUID(), name, kind, file.length(), Protocol.hash(file));
            done = true;
        } finally {
            if (!done) file.delete();
        }
    }

    private Payloads(File file, Protocol.Header header) {
        this.file = file;
        this.header = header;
    }

    static Payloads restore(Context context, String name, byte[] manifest) {
        if (name == null || manifest == null || !name.matches("send-[0-9]+\\.bin")) return null;
        try {
            Protocol.Header header = Protocol.unpack(manifest).header();
            File file = new File(outbox(context), name);
            if (!file.isFile()) file = new File(context.getCacheDir(), name);
            return file.isFile() && file.length() == header.size ? new Payloads(file, header) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static File outbox(Context context) {
        File dir = new File(context.getFilesDir(), "outbox");
        dir.mkdirs();
        return dir;
    }

    private static SharedPreferences transferState(Context context) {
        return context.getSharedPreferences("outbox", Context.MODE_PRIVATE);
    }

    static Payloads remembered(Context context) {
        SharedPreferences state = transferState(context);
        try {
            return restore(context, state.getString("file", null),
                Base64.decode(state.getString("manifest", ""), Base64.NO_WRAP));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    void remember(Context context) throws IOException {
        boolean saved = transferState(context).edit().putString("file", file.getName())
            .putString("manifest", Base64.encodeToString(header.packet(), Base64.NO_WRAP)).commit();
        if (!saved) throw new IOException("无法保存待发送进度");
        File[] previous = outbox(context).listFiles(item -> item.getName().matches("send-[0-9]+\\.bin")
            && !item.equals(file));
        if (previous != null) for (File item : previous) item.delete();
    }

    static Payloads documents(Context context, List<Uri> uris) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        if (uris.isEmpty()) throw new IOException("请选择文件");
        if (uris.size() == 1) {
            Uri uri = uris.get(0);
            String name = name(resolver, uri);
            int kind = name.toLowerCase(Locale.ROOT).endsWith(".apk") ? Protocol.APK : Protocol.FILE;
            return new Payloads(context, name, kind, output -> {
                try (InputStream input = open(resolver, uri)) { copy(input, output, Protocol.LIMIT); }
            });
        }
        return new Payloads(context, "光传文件.zip", Protocol.ARCHIVE, output -> {
            try (ZipOutputStream zip = new ZipOutputStream(output)) {
                Set<String> seen = new HashSet<>();
                long remaining = PACKAGE_INPUT_LIMIT;
                for (Uri uri : uris) {
                    zip.putNextEntry(new ZipEntry(unique(seen, name(resolver, uri))));
                    try (InputStream input = open(resolver, uri)) { remaining -= copy(input, zip, remaining); }
                    zip.closeEntry();
                }
            }
        });
    }

    static Payloads directory(Context context, Uri tree) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        String name = name(resolver, root);
        return new Payloads(context, name + ".zip", Protocol.ARCHIVE, output -> {
            try (ZipOutputStream zip = new ZipOutputStream(output)) {
                new TreeWriter(resolver, tree, zip).walk(rootId, name + "/", 0);
            }
        });
    }

    static Payloads application(Context context, ApplicationInfo info) throws IOException {
        String label = info.packageName;
        String[] paths = info.splitSourceDirs;
        if (paths == null || paths.length == 0) {
            return new Payloads(context, label + ".apk", Protocol.APK, output -> {
                try (InputStream input = new FileInputStream(info.sourceDir)) { copy(input, output, Protocol.LIMIT); }
            });
        }
        if (paths.length + 1 > InstallResult.MAX_APK_ENTRIES) {
            throw new IOException("应用分包数量超过 " + InstallResult.MAX_APK_ENTRIES + " 个");
        }
        return new Payloads(context, label + ".apks", Protocol.SPLIT, output -> {
            try (ZipOutputStream zip = new ZipOutputStream(output)) {
                long remaining = addApk(zip, info.sourceDir, "base.apk", PACKAGE_INPUT_LIMIT);
                for (int i = 0; i < paths.length; i++) {
                    remaining = addApk(zip, paths[i], "split_" + i + ".apk", remaining);
                }
            }
        });
    }

    private static long addApk(ZipOutputStream zip, String path, String name, long remaining) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        try (InputStream input = new FileInputStream(path)) { remaining -= copy(input, zip, remaining); }
        zip.closeEntry();
        return remaining;
    }

    private static final class TreeWriter {
        final ContentResolver resolver;
        final Uri tree;
        final ZipOutputStream zip;
        long remaining = PACKAGE_INPUT_LIMIT;
        int entries;

        TreeWriter(ContentResolver resolver, Uri tree, ZipOutputStream zip) {
            this.resolver = resolver;
            this.tree = tree;
            this.zip = zip;
        }

        void walk(String id, String path, int depth) throws IOException {
            if (depth > 64) throw new IOException("文件夹层级超过 64 层");
            zip.putNextEntry(new ZipEntry(path));
            zip.closeEntry();
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
            String[] fields = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE};
            try (Cursor cursor = resolver.query(children, fields, null, null, null)) {
                if (cursor == null) throw new IOException("无法读取文件夹");
                Set<String> seen = new HashSet<>();
                while (cursor.moveToNext()) {
                    if (++entries > 10000) throw new IOException("文件夹项目超过 10,000 个");
                    String childId = cursor.getString(0);
                    String childPath = path + unique(seen, Protocol.safeName(cursor.getString(1)));
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2))) {
                        walk(childId, childPath + "/", depth + 1);
                    } else {
                        zip.putNextEntry(new ZipEntry(childPath));
                        Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, childId);
                        try (InputStream input = open(resolver, uri)) { remaining -= copy(input, zip, remaining); }
                        zip.closeEntry();
                    }
                }
            }
        }
    }

    private static String unique(Set<String> seen, String name) {
        if (seen.add(name.toLowerCase(Locale.ROOT))) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int index = 2;; index++) {
            String candidate = base + " (" + index + ")" + ext;
            if (seen.add(candidate.toLowerCase(Locale.ROOT))) return candidate;
        }
    }

    private static String name(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return Protocol.safeName(cursor.getString(0));
        }
        return Protocol.safeName(uri.getLastPathSegment());
    }

    private static InputStream open(ContentResolver resolver, Uri uri) throws IOException {
        InputStream stream = resolver.openInputStream(uri);
        if (stream == null) throw new IOException("无法打开所选文件");
        return stream;
    }

    static long copy(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[65536];
        long size = 0;
        for (int read; (read = input.read(buffer)) != -1;) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            size += read;
            if (size > limit) throw new IOException("文件或打包内容超出大小上限");
            output.write(buffer, 0, read);
        }
        return size;
    }

    private static final class BoundedOutput extends FilterOutputStream {
        long size;
        BoundedOutput(OutputStream output) { super(output); }

        @Override public void write(int value) throws IOException {
            reserve(1);
            out.write(value);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            reserve(length);
            out.write(bytes, offset, length);
        }

        private void reserve(int length) throws IOException {
            size += length;
            if (size > Protocol.LIMIT) throw new IOException("每次最多传输 128 MiB");
        }
    }
}
