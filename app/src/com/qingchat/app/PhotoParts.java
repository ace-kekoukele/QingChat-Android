package com.qingchat.app;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.UUID;

/**
 * 聊天图片的本地处理工具（自用，无第三方依赖）：
 * - {@link #importPhoto}：在后台线程读取用户选择的 content URI（SAF/MediaStore/Provider），
 *   限制输入大小与解码内存，按 Exif 修正方向，重新编码为去元数据的 JPEG
 *   （长边约 1600px、单张约 1MB 以内），以 "UUID.jpg" 文件名存入
 *   noBackupFilesDir/photos，只返回文件名；
 * - {@link #preview}：只读私有 photos 目录内的合法 UUID.jpg，生成手机预览缩略图；
 * - {@link #dataUrl}：仅在用户明确点击发送后调用，返回 Base64 NO_WRAP 的 data URL；
 * - {@link #delete}：仅删除私有 photos 目录内的合法 UUID.jpg，用于移除尚未发送的副本。
 * 本类不写任何日志，不把图片内容或路径拼进异常信息；所有外部传入的文件名都必须通过严格校验。
 */
final class PhotoParts {

    /** 导入后长边目标（像素）。 */
    static final int TARGET_EDGE = 1600;
    /** 单张私有副本大小上限：1 MiB。 */
    static final int MAX_OUTPUT_BYTES = 1024 * 1024;
    /** 单个输入源大小上限：24 MiB。 */
    static final int MAX_INPUT_BYTES = 24 * 1024 * 1024;
    /** 预览缩略图长边上限（调用方传入更大值时按此截断）。 */
    static final int MAX_PREVIEW_EDGE = 1024;
    /** 导入解码阶段的像素上限，约 32MB ARGB_8888。 */
    static final int MAX_IMPORT_DECODED_PIXELS = 8_000_000;
    /** 预览解码阶段的像素上限，约 16MB ARGB_8888。 */
    static final int MAX_PREVIEW_DECODED_PIXELS = 4_000_000;

    private static final int MAX_SOURCE_DIMENSION = 100_000;
    private static final int MAX_ENCODE_ATTEMPTS = 16;
    private static final int INITIAL_JPEG_QUALITY = 85;
    private static final int MIN_JPEG_QUALITY = 60;
    private static final int QUALITY_STEP = 8;
    private static final int RESET_JPEG_QUALITY = 78;
    private static final double SHRINK_FACTOR = 0.8;
    private static final String PHOTO_DIR = "photos";
    private static final String JPEG_EXT = ".jpg";
    private static final String DATA_URL_PREFIX = "data:image/jpeg;base64,";

    private PhotoParts() {
    }

    /**
     * 导入一张用户选择的图片，返回仅含文件名的 "UUID.jpg"。
     * 仅接受 content:// URI；涉及解码与重编码，需在后台线程调用。
     */
    static String importPhoto(Context ctx, Uri uri) throws IOException {
        if (ctx == null) throw new IOException("上下文不可用");
        if (uri == null) throw new IOException("未选择图片");
        if (!"content".equalsIgnoreCase(uri.getScheme())) throw new IOException("仅支持 content URI");
        String authority = uri.getAuthority();
        if (authority == null || authority.isEmpty()) throw new IOException("图片地址无效");

        byte[] raw = readUriBytes(ctx, uri, MAX_INPUT_BYTES);
        if (raw.length == 0) throw new IOException("图片文件为空");

        Bitmap oriented = null;
        try {
            oriented = decodeAndOrient(raw, TARGET_EDGE);
            // 解码完成后尽早释放原始字节引用，降低编码阶段的峰值内存。
            raw = null;
            byte[] jpeg = encodeJpegWithinLimit(oriented, MAX_OUTPUT_BYTES);
            File dir = ensurePhotosDir(ctx);
            return writePhoto(dir, jpeg);
        } catch (OutOfMemoryError e) {
            throw new IOException("图片过大，内存不足", e);
        } finally {
            if (oriented != null) oriented.recycle();
        }
    }

    /**
     * 生成预览缩略图：长边不超过 edgePx（上限 {@link #MAX_PREVIEW_EDGE}），不放大。
     * 只允许读取 photos 目录内合法的 UUID.jpg；非法文件名、路径逃逸或文件缺失均抛 IOException。
     */
    static Bitmap preview(Context ctx, String fileName, int edgePx) throws IOException {
        if (edgePx <= 0) throw new IOException("缩略图尺寸无效");
        int targetEdge = Math.min(edgePx, MAX_PREVIEW_EDGE);
        File dir = photosDir(ctx);
        File file = resolvePhotoFile(dir, fileName);
        if (!file.isFile()) throw new IOException("图片不存在");
        long length = file.length();
        if (length <= 0 || length > MAX_OUTPUT_BYTES) throw new IOException("图片文件无效");

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        int srcW = bounds.outWidth;
        int srcH = bounds.outHeight;
        if (srcW <= 0 || srcH <= 0 || !isImageMime(bounds.outMimeType)) {
            throw new IOException("无法读取图片");
        }
        if (srcW > MAX_SOURCE_DIMENSION || srcH > MAX_SOURCE_DIMENSION) {
            throw new IOException("图片尺寸异常");
        }

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = computeSampleSize(srcW, srcH, targetEdge, MAX_PREVIEW_DECODED_PIXELS);
        opts.inScaled = false;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded;
        try {
            decoded = BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
        } catch (OutOfMemoryError e) {
            throw new IOException("图片过大，内存不足", e);
        }
        if (decoded == null) throw new IOException("无法读取图片");

        int dw = decoded.getWidth();
        int dh = decoded.getHeight();
        int[] target = scaledSize(dw, dh, targetEdge);
        if (target[0] == dw && target[1] == dh) return decoded;
        Bitmap scaled;
        try {
            scaled = Bitmap.createScaledBitmap(decoded, target[0], target[1], true);
        } catch (OutOfMemoryError e) {
            decoded.recycle();
            throw new IOException("图片过大，内存不足", e);
        }
        if (scaled != decoded) decoded.recycle();
        return scaled;
    }

    /**
     * 仅在用户点击发送后调用：把私有副本编码为 "data:image/jpeg;base64,..."（Base64 NO_WRAP）。
     * 调用方不得记录返回值或图片内容。
     */
    static String dataUrl(Context ctx, String fileName) throws IOException {
        File dir = photosDir(ctx);
        File file = resolvePhotoFile(dir, fileName);
        byte[] bytes = readStoredPhoto(file);
        return DATA_URL_PREFIX + Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    /**
     * 删除尚未发送的私有副本。文件名非法或不在 photos 目录内时静默忽略，绝不删除目录外文件。
     */
    static void delete(Context ctx, String fileName) {
        if (ctx == null || !isValidPhotoName(fileName)) return;
        try {
            File file = resolvePhotoFile(photosDir(ctx), fileName);
            if (file.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        } catch (IOException ignored) {
            // 目录不可用或路径校验失败：什么都不做。
        }
    }

    // ---------- 以下为纯逻辑辅助方法（包内可见，便于离线单测） ----------

    /** 严格校验缓存文件名：必须恰好是 UUID.randomUUID().toString() + ".jpg"（小写、40 字符）。 */
    static boolean isValidPhotoName(String name) {
        if (name == null || name.length() != 40 || !name.endsWith(JPEG_EXT)) return false;
        String base = name.substring(0, 36);
        try {
            return UUID.fromString(base).toString().equals(base);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 把合法文件名解析为 photos 目录内的规范文件。
     * 非法文件名、符号链接逃逸或父目录不等于 photos 目录时抛 IOException。
     */
    static File resolvePhotoFile(File photosDir, String name) throws IOException {
        if (photosDir == null) throw new IOException("照片目录不可用");
        if (!isValidPhotoName(name)) throw new IOException("非法的图片文件名");
        File dirCanonical = photosDir.getCanonicalFile();
        File candidate = new File(dirCanonical, name);
        File fileCanonical = candidate.getCanonicalFile();
        if (!dirCanonical.equals(fileCanonical.getParentFile())) {
            throw new IOException("非法的图片路径");
        }
        if (candidate.exists() || Files.isSymbolicLink(candidate.toPath())) {
            // 已存在的文件再按真实路径复核一次，防止符号链接逃逸（部分平台 getCanonicalFile 不解析符号链接）。
            File real = candidate.toPath().toRealPath().toFile();
            File realDir = dirCanonical.toPath().toRealPath().toFile();
            if (!realDir.equals(real.getParentFile())) {
                throw new IOException("非法的图片路径");
            }
            return real;
        }
        return fileCanonical;
    }

    /**
     * 计算 2 的幂 inSampleSize：优先让解码后长边落在 [targetEdge, 2*targetEdge)，
     * 再用 maxDecodedPixels 兜底限制解码像素数（防超大图/解压炸弹占用过多内存）。
     */
    static int computeSampleSize(int width, int height, int targetEdge, long maxDecodedPixels) {
        if (width <= 0 || height <= 0) return 1;
        if (targetEdge < 1) targetEdge = 1;
        if (maxDecodedPixels < 1) maxDecodedPixels = 1;
        long maxDim = Math.max(width, height);
        long minDim = Math.min(width, height);
        int sample = 1;
        while (maxDim / sample >= (long) targetEdge * 2L && (long) sample * 2L <= minDim) {
            sample *= 2;
        }
        while (sample < (1 << 30)
                && ((long) (width / sample)) * (height / sample) > maxDecodedPixels) {
            sample *= 2;
        }
        return sample;
    }

    /** 按长边 maxEdge 等比缩小（不放大），宽高至少 1px。 */
    static int[] scaledSize(int width, int height, int maxEdge) {
        int safeW = Math.max(1, width);
        int safeH = Math.max(1, height);
        int edge = Math.max(1, maxEdge);
        int longEdge = Math.max(safeW, safeH);
        if (longEdge <= edge) return new int[]{safeW, safeH};
        double scale = (double) edge / (double) longEdge;
        int w = (int) Math.round(safeW * scale);
        int h = (int) Math.round(safeH * scale);
        w = Math.max(1, Math.min(edge, w));
        h = Math.max(1, Math.min(edge, h));
        return new int[]{w, h};
    }

    /** 压缩超限时的下一步尺寸：每次缩到 80%，宽高至少 1px。 */
    static int[] shrinkSize(int width, int height) {
        int w = Math.max(1, (int) Math.floor(Math.max(1, width) * SHRINK_FACTOR));
        int h = Math.max(1, (int) Math.floor(Math.max(1, height) * SHRINK_FACTOR));
        return new int[]{w, h};
    }

    /** 把已编码的 JPEG 写入 dir，临时文件 + 同目录重命名，返回 "UUID.jpg" 文件名。 */
    static String writePhoto(File dir, byte[] jpeg) throws IOException {
        if (dir == null || !dir.isDirectory()) throw new IOException("图片目录不可用");
        if (jpeg == null || jpeg.length == 0) throw new IOException("图片数据为空");
        if (jpeg.length > MAX_OUTPUT_BYTES) throw new IOException("图片超出大小限制");
        String name = UUID.randomUUID().toString() + JPEG_EXT;
        File dest = new File(dir, name);
        File tmp = File.createTempFile(".photo-", ".tmp", dir);
        boolean saved = false;
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(jpeg);
                out.flush();
                try {
                    out.getFD().sync();
                } catch (IOException ignored) {
                    // 部分文件系统不支持 sync，不影响写入结果。
                }
            }
            if (!tmp.renameTo(dest)) throw new IOException("无法保存图片");
            saved = true;
            return name;
        } finally {
            if (!saved) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    // ---------- 以下为 Android 相关的私有实现 ----------

    private static File ensurePhotosDir(Context ctx) throws IOException {
        File dir = photosDir(ctx);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建图片目录");
        }
        return dir;
    }

    private static File photosDir(Context ctx) throws IOException {
        if (ctx == null) throw new IOException("上下文不可用");
        Context app = ctx.getApplicationContext();
        Context baseCtx = app != null ? app : ctx;
        File base = baseCtx.getNoBackupFilesDir();
        if (base == null) throw new IOException("应用私有目录不可用");
        return new File(base, PHOTO_DIR);
    }

    private static byte[] readUriBytes(Context ctx, Uri uri, int maxBytes) throws IOException {
        ContentResolver resolver = ctx.getContentResolver();
        if (resolver == null) throw new IOException("无法访问图片");
        InputStream in;
        try {
            in = resolver.openInputStream(uri);
        } catch (SecurityException e) {
            throw new IOException("没有读取该图片的权限", e);
        } catch (IllegalArgumentException e) {
            throw new IOException("无法读取所选图片", e);
        }
        if (in == null) throw new IOException("无法读取所选图片");
        try (InputStream stream = in) {
            return readBounded(stream, maxBytes);
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[16 * 1024];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n == 0) continue;
            if (n > maxBytes - total) throw new IOException("图片文件过大");
            out.write(buf, 0, n);
            total += n;
        }
        return out.toByteArray();
    }

    private static byte[] readStoredPhoto(File file) throws IOException {
        if (!file.isFile()) throw new IOException("图片不存在");
        long length = file.length();
        if (length <= 0) throw new IOException("图片文件为空");
        if (length > MAX_OUTPUT_BYTES) throw new IOException("图片文件超出大小限制");
        try (InputStream in = new FileInputStream(file)) {
            byte[] data = readBounded(in, MAX_OUTPUT_BYTES);
            if (data.length == 0) throw new IOException("图片文件为空");
            return data;
        }
    }

    private static Bitmap decodeAndOrient(byte[] data, int maxEdge) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        int srcW = bounds.outWidth;
        int srcH = bounds.outHeight;
        if (srcW <= 0 || srcH <= 0 || !isImageMime(bounds.outMimeType)) {
            throw new IOException("不支持的图片格式");
        }
        if (srcW > MAX_SOURCE_DIMENSION || srcH > MAX_SOURCE_DIMENSION) {
            throw new IOException("图片尺寸异常");
        }

        int sample = computeSampleSize(srcW, srcH, maxEdge, MAX_IMPORT_DECODED_PIXELS);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inScaled = false;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        if (decoded == null) throw new IOException("无法解码图片");

        int orientation = readExifOrientation(data);
        double scale = Math.min(1.0,
                (double) maxEdge / Math.max(decoded.getWidth(), decoded.getHeight()));
        try {
            return applyOrientationAndScale(decoded, orientation, scale);
        } catch (OutOfMemoryError e) {
            decoded.recycle();
            throw e;
        }
    }

    private static int readExifOrientation(byte[] data) {
        try {
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(data));
            return exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException e) {
            // 非 JPEG 或元数据损坏时按正常方向处理。
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    /**
     * 把 Exif 方向修正与缩放合并到一次矩阵变换中，只分配一张目标位图。
     * 变换成功后回收源位图；无变换时直接返回源位图。
     */
    private static Bitmap applyOrientationAndScale(Bitmap src, int orientation, double scale) {
        int w = src.getWidth();
        int h = src.getHeight();
        Matrix matrix = new Matrix();
        boolean transform = false;
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                matrix.setScale(-1f, 1f);
                transform = true;
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                matrix.setRotate(180f);
                transform = true;
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                matrix.setRotate(180f);
                matrix.postScale(-1f, 1f);
                transform = true;
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                matrix.setRotate(90f);
                matrix.postScale(-1f, 1f);
                transform = true;
                break;
            case ExifInterface.ORIENTATION_ROTATE_90:
                matrix.setRotate(90f);
                transform = true;
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                matrix.setRotate(-90f);
                matrix.postScale(-1f, 1f);
                transform = true;
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                matrix.setRotate(-90f);
                transform = true;
                break;
            default:
                break;
        }
        if (scale < 1.0) {
            float s = (float) scale;
            if (transform) {
                matrix.postScale(s, s);
            } else {
                matrix.setScale(s, s);
                transform = true;
            }
        }
        if (!transform) return src;
        Bitmap out = Bitmap.createBitmap(src, 0, 0, w, h, matrix, true);
        if (out != src) src.recycle();
        return out;
    }

    /** 先逐级降质量，仍超限再缩尺寸并重置质量；保证在有限次数内结束或抛 IOException。 */
    private static byte[] encodeJpegWithinLimit(Bitmap source, int maxBytes) throws IOException {
        Bitmap working = source;
        try {
            int quality = INITIAL_JPEG_QUALITY;
            for (int attempt = 0; attempt < MAX_ENCODE_ATTEMPTS; attempt++) {
                byte[] jpeg = compressJpeg(working, quality);
                if (jpeg.length <= maxBytes) return jpeg;
                if (quality > MIN_JPEG_QUALITY) {
                    quality -= QUALITY_STEP;
                } else {
                    int w = working.getWidth();
                    int h = working.getHeight();
                    int[] next = shrinkSize(w, h);
                    if (next[0] == w && next[1] == h) break;
                    Bitmap smaller = Bitmap.createScaledBitmap(working, next[0], next[1], true);
                    if (smaller != working && working != source) working.recycle();
                    working = smaller;
                    quality = RESET_JPEG_QUALITY;
                }
            }
        } finally {
            if (working != source) working.recycle();
        }
        throw new IOException("图片无法压缩到大小限制内");
    }

    private static byte[] compressJpeg(Bitmap bitmap, int quality) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256 * 1024);
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
            throw new IOException("图片编码失败");
        }
        return out.toByteArray();
    }

    private static boolean isImageMime(String mimeType) {
        return mimeType != null && mimeType.startsWith("image/");
    }
}
