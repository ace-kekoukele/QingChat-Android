package com.qingchat.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 轻量 FileProvider 替代：只暴露应用私有缓存目录 cacheDir/attach 下的文件，无第三方依赖。
 * 供拍照输出 URI 使用（相机 App 通过临时 URI 授权写入）。
 *
 * 需要在 AndroidManifest.xml 的 <application> 中声明：
 * <provider
 *     android:name=".PhotoProvider"
 *     android:authorities="com.qingchat.app.photos"
 *     android:exported="false"
 *     android:grantUriPermissions="true" />
 */
public final class PhotoProvider extends ContentProvider {

    static final String AUTHORITY = "com.qingchat.app.photos";
    private static final String DIR_NAME = "attach";
    private static final long STALE_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final long EMPTY_STALE_MS = 60L * 60L * 1000L;

    static File attachDir(Context context) {
        File dir = new File(context.getCacheDir(), DIR_NAME);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    static boolean isAvailable(Context context) {
        try {
            return context.getPackageManager().resolveContentProvider(AUTHORITY, 0) != null;
        } catch (Exception e) {
            return false;
        }
    }

    static File newFile(Context context, String extension) throws IOException {
        File dir = attachDir(context);
        String ext = (extension == null || extension.isEmpty()) ? "jpg" : extension;
        for (int attempt = 0; attempt < 5; attempt++) {
            String name = "attach_" + System.currentTimeMillis() + "_"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 10) + "." + ext;
            File file = new File(dir, name);
            if (file.createNewFile()) return file;
        }
        throw new IOException("Unable to create attachment file");
    }

    static Uri uriFor(Context context, File file) {
        try {
            File dir = attachDir(context).getCanonicalFile();
            File target = file.getCanonicalFile();
            if (!dir.equals(target.getParentFile())) {
                throw new IllegalArgumentException("File outside attach dir");
            }
            return new Uri.Builder().scheme("content").authority(AUTHORITY)
                    .appendPath(DIR_NAME).appendPath(target.getName()).build();
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid attachment file", e);
        }
    }

    /** 清理超过 7 天（或空文件超过 1 小时）的缓存照片，后台线程调用。 */
    static void cleanupStale(Context context) {
        try {
            File dir = attachDir(context);
            File[] files = dir.listFiles();
            if (files == null) return;
            long now = System.currentTimeMillis();
            for (File f : files) {
                if (!f.isFile()) continue;
                long age = now - f.lastModified();
                if (age > STALE_MS || (f.length() == 0 && age > EMPTY_STALE_MS)) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    private File resolve(Uri uri) {
        Context context = getContext();
        if (context == null || uri == null) return null;
        List<String> segments = uri.getPathSegments();
        if (segments == null || segments.size() != 2 || !DIR_NAME.equals(segments.get(0))) return null;
        String name = segments.get(1);
        if (name == null || name.isEmpty()) return null;
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.contains("..") || name.startsWith(".")) {
            return null;
        }
        try {
            File dir = attachDir(context).getCanonicalFile();
            File file = new File(dir, name).getCanonicalFile();
            if (!dir.equals(file.getParentFile())) return null;
            return file;
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        File file = resolve(uri);
        boolean exists = file != null && file.isFile();
        String[] columns = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(columns, exists ? 1 : 0);
        if (exists) {
            Object[] row = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                String column = columns[i];
                if (OpenableColumns.DISPLAY_NAME.equals(column)) {
                    row[i] = file.getName();
                } else if (OpenableColumns.SIZE.equals(column)) {
                    row[i] = file.length();
                } else {
                    row[i] = null;
                }
            }
            cursor.addRow(row);
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        File file = resolve(uri);
        String name = file != null ? file.getName() : (uri != null ? uri.getLastPathSegment() : null);
        if (name == null) return "application/octet-stream";
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.US) : "";
        switch (ext) {
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "webp":
                return "image/webp";
            case "gif":
                return "image/gif";
            case "heic":
                return "image/heic";
            case "heif":
                return "image/heif";
            case "txt":
                return "text/plain";
            default:
                return "application/octet-stream";
        }
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolve(uri);
        if (file == null) throw new FileNotFoundException("Invalid attachment uri");
        if (!file.isFile()) throw new FileNotFoundException("Attachment not found");
        int modeBits;
        try {
            modeBits = ParcelFileDescriptor.parseMode(mode);
        } catch (IllegalArgumentException e) {
            throw new SecurityException("Unsupported mode: " + mode);
        }
        return ParcelFileDescriptor.open(file, modeBits);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("insert not supported");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("delete not supported");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("update not supported");
    }
}
