package com.qingchat.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * PhotoParts 离线主机 JVM 测试：只验证纯逻辑（文件名/路径校验、采样与缩放、压缩步进、落盘）
 * 以及公开方法签名契约。不访问设备、网络或任何真实照片，临时文件仅落在系统临时目录。
 */
public class PhotoPartsTest {

    private static final String VALID = "123e4567-e89b-12d3-a456-426614174000.jpg";

    private interface TestBody {
        void run() throws Exception;
    }

    private interface IoBody {
        void run() throws Exception;
    }

    private static int passed = 0;
    private static int failed = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) {
        run("class and method contract", PhotoPartsTest::testContract);
        run("public entry points guard invalid arguments", PhotoPartsTest::testEntryPointGuards);
        run("isValidPhotoName: accepts only canonical UUID.jpg", PhotoPartsTest::testValidPhotoName);
        run("resolvePhotoFile: confines to photos directory", PhotoPartsTest::testResolvePhotoFile);
        run("computeSampleSize: import policy", PhotoPartsTest::testSampleSizeImport);
        run("computeSampleSize: preview policy", PhotoPartsTest::testSampleSizePreview);
        run("scaledSize: downscale only, preserve aspect", PhotoPartsTest::testScaledSize);
        run("shrinkSize: always shrinks toward 1x1", PhotoPartsTest::testShrinkSize);
        run("writePhoto: UUID.jpg atomic write and limits", PhotoPartsTest::testWritePhoto);

        System.out.println();
        System.out.println("checks passed: " + passed + ", failed: " + failed);
        if (failed > 0) {
            for (String f : failures) {
                System.out.println("FAILED: " + f);
            }
            throw new AssertionError(failed + " check(s) failed");
        }
        System.out.println("PASS PhotoPartsTest (" + passed + " checks)");
    }

    private static void run(String name, TestBody body) {
        int passBefore = passed;
        int failBefore = failed;
        try {
            body.run();
        } catch (Throwable t) {
            failed++;
            failures.add(name + ": unexpected " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        if (failed == failBefore) {
            System.out.println("PASS " + name + " (" + (passed - passBefore) + " checks)");
        } else {
            System.out.println("FAIL " + name + " (" + (failed - failBefore) + " failed)");
        }
    }

    private static void check(boolean condition, String message) {
        if (condition) {
            passed++;
        } else {
            failed++;
            failures.add(message);
        }
    }

    private static void expectIOException(IoBody body, String message) throws Exception {
        boolean threw = false;
        try {
            body.run();
        } catch (IOException expected) {
            threw = true;
        }
        check(threw, message);
    }

    // ---------- 契约 ----------

    private static void testContract() throws Exception {
        check(Modifier.isFinal(PhotoParts.class.getModifiers()), "PhotoParts must be final");
        check(!Modifier.isPublic(PhotoParts.class.getModifiers()), "PhotoParts is package-private");
        Constructor<?>[] ctors = PhotoParts.class.getDeclaredConstructors();
        check(ctors.length == 1 && Modifier.isPrivate(ctors[0].getModifiers()),
                "PhotoParts has a single private constructor");

        Method importPhoto = PhotoParts.class.getDeclaredMethod("importPhoto", Context.class, Uri.class);
        check(Modifier.isStatic(importPhoto.getModifiers()), "importPhoto is static");
        check(!Modifier.isPublic(importPhoto.getModifiers()), "importPhoto is package-private");
        check(importPhoto.getReturnType() == String.class, "importPhoto returns String");
        check(declaresIOException(importPhoto), "importPhoto throws IOException");

        Method preview = PhotoParts.class.getDeclaredMethod("preview", Context.class, String.class, int.class);
        check(Modifier.isStatic(preview.getModifiers()), "preview is static");
        check(!Modifier.isPublic(preview.getModifiers()), "preview is package-private");
        check(preview.getReturnType() == Bitmap.class, "preview returns Bitmap");
        check(declaresIOException(preview), "preview throws IOException");

        Method dataUrl = PhotoParts.class.getDeclaredMethod("dataUrl", Context.class, String.class);
        check(Modifier.isStatic(dataUrl.getModifiers()), "dataUrl is static");
        check(!Modifier.isPublic(dataUrl.getModifiers()), "dataUrl is package-private");
        check(dataUrl.getReturnType() == String.class, "dataUrl returns String");
        check(declaresIOException(dataUrl), "dataUrl throws IOException");

        Method delete = PhotoParts.class.getDeclaredMethod("delete", Context.class, String.class);
        check(Modifier.isStatic(delete.getModifiers()), "delete is static");
        check(!Modifier.isPublic(delete.getModifiers()), "delete is package-private");
        check(delete.getReturnType() == void.class, "delete returns void");
        check(delete.getExceptionTypes().length == 0, "delete declares no checked exceptions");
    }

    private static boolean declaresIOException(Method method) {
        for (Class<?> t : method.getExceptionTypes()) {
            if (t == IOException.class) return true;
        }
        return false;
    }

    /** 这些入口在触碰任何 Android 实现前就完成参数校验，可在主机 JVM 上直接验证。 */
    private static void testEntryPointGuards() throws Exception {
        expectIOException(() -> PhotoParts.importPhoto(null, null),
                "importPhoto rejects null ctx/uri");
        expectIOException(() -> PhotoParts.preview(null, VALID, 256),
                "preview rejects null ctx");
        expectIOException(() -> PhotoParts.preview(null, VALID, 0),
                "preview rejects non-positive edgePx before touching storage");
        expectIOException(() -> PhotoParts.dataUrl(null, VALID),
                "dataUrl rejects null ctx");
        PhotoParts.delete(null, VALID);
        PhotoParts.delete(null, "../" + VALID);
        passed++;
    }

    // ---------- 文件名与路径 ----------

    private static void testValidPhotoName() {
        check(PhotoParts.isValidPhotoName(VALID), "fixed canonical UUID.jpg accepted");
        for (int i = 0; i < 50; i++) {
            String name = UUID.randomUUID().toString() + ".jpg";
            check(PhotoParts.isValidPhotoName(name), "random UUID.jpg accepted: " + name);
        }

        String base = VALID.substring(0, 36);
        String[] bad = {
                null, "", " ", ".jpg", "x", "x.jpg",
                base, base + ".jpeg", base + ".png", base + ".JPG", base + ".jpg.jpg",
                base + ".jpg.tmp", base + ".jpg ", " " + base + ".jpg", base + ".jpg\n",
                base + ".jpg\u0000",
                "../" + VALID, "..\\" + VALID, "photos/" + VALID, "photos\\" + VALID,
                "/" + VALID, "\\" + VALID, "C:\\" + VALID, "file://" + VALID,
                VALID + "/..", VALID + "/../" + VALID, "..%2F" + VALID, "%2e%2e%2f" + VALID,
                base.toUpperCase() + ".jpg", VALID.toUpperCase(),
                "123e4567e89b12d3a456426614174000.jpg",
                "1-2-3-4-5.jpg",
                "123e4567-e89b-12d3-a456-42661417400g.jpg",
                "123e4567-e89b-12d3-a456-42661417400.jpg",
                "123e4567-e89b-12d3-a456-4266141740000.jpg",
                "123e4567-e89b-12d3-a456-42661417400\u0000.jpg",
                "123e4567-e89b-12d3-a456-426614174000.jpg\u0000",
        };
        for (String name : bad) {
            check(!PhotoParts.isValidPhotoName(name), "rejects invalid name: " + describe(name));
        }
    }

    private static void testResolvePhotoFile() throws Exception {
        Path tmp = Files.createTempDirectory("photoparts-resolve-");
        Path photos = Files.createDirectory(tmp.resolve("photos"));
        Path outside = Files.createTempDirectory("photoparts-outside-");
        try {
            File dir = photos.toFile();
            File resolved = PhotoParts.resolvePhotoFile(dir, VALID);
            check(resolved.getName().equals(VALID), "resolved file keeps canonical name");
            check(resolved.getParentFile().equals(dir.getCanonicalFile()),
                    "resolved parent is canonical photos directory");
            check(!resolved.exists(), "resolve does not require the file to exist");

            String[] bad = {
                    null, "", "../" + VALID, "..\\" + VALID, "sub/" + VALID, "sub\\" + VALID,
                    "/" + VALID, "C:\\" + VALID, new File(dir, VALID).getAbsolutePath(),
                    VALID.toUpperCase(), VALID.replace(".jpg", ".jpeg"),
                    "..%2F" + VALID, VALID + "/../" + VALID,
            };
            for (String name : bad) {
                expectIOException(() -> PhotoParts.resolvePhotoFile(dir, name),
                        "resolve rejects: " + describe(name));
            }
            expectIOException(() -> PhotoParts.resolvePhotoFile(null, VALID), "resolve rejects null dir");

            // 符号链接逃逸：Windows 非开发者模式可能无法创建符号链接，此时跳过而非失败。
            String linkName = UUID.randomUUID().toString() + ".jpg";
            Path link = photos.resolve(linkName);
            Path target = outside.resolve("secret.jpg");
            Files.write(target, new byte[]{1, 2, 3});
            try {
                Files.createSymbolicLink(link, target);
                expectIOException(() -> PhotoParts.resolvePhotoFile(dir, linkName),
                        "resolve rejects symlink escaping photos directory");
            } catch (UnsupportedOperationException | IOException | SecurityException skipped) {
                System.out.println("  (symlink escape check skipped: "
                        + skipped.getClass().getSimpleName() + ")");
            }
        } finally {
            deleteRecursively(tmp.toFile());
            deleteRecursively(outside.toFile());
        }
    }

    // ---------- 采样与缩放 ----------

    private static void testSampleSizeImport() {
        int t = PhotoParts.TARGET_EDGE;
        long cap = PhotoParts.MAX_IMPORT_DECODED_PIXELS;
        checkSample(800, 600, t, cap, 1);
        checkSample(1600, 1200, t, cap, 1);
        checkSample(1601, 1200, t, cap, 1);
        checkSample(3199, 2400, t, cap, 1);
        checkSample(3200, 2400, t, cap, 2);
        checkSample(4000, 3000, t, cap, 2);
        checkSample(4032, 3024, t, cap, 2);
        checkSample(8000, 6000, t, cap, 4);
        checkSample(3000, 3000, t, cap, 2);
        checkSample(3200, 3200, t, cap, 2);
        checkSample(10000, 10000, t, cap, 4);
        checkSample(12000, 12000, t, cap, 8);
        checkSample(65535, 65535, t, cap, 32);
        checkSample(100000, 100000, t, cap, 64);
        checkSample(100000, 1, t, cap, 1);
        checkSample(1, 100000, t, cap, 1);
        checkSample(1, 1, t, cap, 1);
        checkSample(0, 100, t, cap, 1);
        checkSample(-5, 100, t, cap, 1);

        int[] dims = {1, 17, 500, 1600, 2400, 3200, 4000, 6000, 12345, 100000};
        for (int w : dims) {
            for (int h : dims) {
                checkSampleInvariants(w, h, t, cap);
            }
        }
    }

    private static void testSampleSizePreview() {
        int t = 256;
        long cap = PhotoParts.MAX_PREVIEW_DECODED_PIXELS;
        checkSample(400, 300, t, cap, 1);
        checkSample(500, 375, t, cap, 1);
        checkSample(512, 512, t, cap, 2);
        checkSample(800, 600, t, cap, 2);
        checkSample(1024, 768, t, cap, 4);
        checkSample(4000, 3000, t, cap, 8);

        int big = PhotoParts.MAX_PREVIEW_EDGE;
        checkSample(1024, 1024, big, cap, 1);
        checkSample(1600, 1600, big, cap, 1);
        checkSample(2048, 2048, big, cap, 2);
        checkSample(3000, 3000, big, cap, 2);
        checkSample(4000, 4000, big, cap, 2);
        checkSample(4096, 4096, big, cap, 4);
        checkSample(5000, 5000, big, cap, 4);
        checkSample(100000, 100000, big, cap, 64);

        int[] dims = {1, 17, 500, 1600, 2400, 3200, 4000, 6000, 12345, 100000};
        for (int w : dims) {
            for (int h : dims) {
                checkSampleInvariants(w, h, big, cap);
            }
        }
    }

    private static void checkSample(int w, int h, int target, long cap, int expected) {
        int sample = PhotoParts.computeSampleSize(w, h, target, cap);
        check(sample == expected, "sample(" + w + "x" + h + ", target=" + target + ") expected "
                + expected + " got " + sample);
        check(sample >= 1 && (sample & (sample - 1)) == 0, "sample is power of two: " + sample);
        if (w > 0 && h > 0) {
            long dw = w / sample;
            long dh = h / sample;
            check(dw >= 1 && dh >= 1, "decoded dims positive: " + dw + "x" + dh);
            check(dw * dh <= cap, "decoded pixels within cap: " + (dw * dh) + " <= " + cap);
        }
    }

    private static void checkSampleInvariants(int w, int h, int target, long cap) {
        int sample = PhotoParts.computeSampleSize(w, h, target, cap);
        check(sample >= 1 && (sample & (sample - 1)) == 0,
                "grid sample power of two: " + w + "x" + h + " -> " + sample);
        long dw = w / sample;
        long dh = h / sample;
        check(dw >= 1 && dh >= 1, "grid decoded dims positive: " + w + "x" + h + " -> " + dw + "x" + dh);
        check(dw * dh <= cap, "grid decoded pixels within cap: " + w + "x" + h
                + " -> " + (dw * dh) + " <= " + cap);
        check(Math.max(dw, dh) < (long) target * 2L || (long) sample * 2L > Math.min(w, h),
                "grid long edge below 2*target unless limited by short edge: " + w + "x" + h);
    }

    private static void testScaledSize() {
        checkSize(PhotoParts.scaledSize(4000, 3000, 1600), 1600, 1200, "4000x3000 -> 1600");
        checkSize(PhotoParts.scaledSize(3000, 4000, 1600), 1200, 1600, "3000x4000 -> 1600");
        checkSize(PhotoParts.scaledSize(4032, 3024, 1600), 1600, 1200, "4032x3024 -> 1600");
        checkSize(PhotoParts.scaledSize(800, 600, 1600), 800, 600, "no upscale");
        checkSize(PhotoParts.scaledSize(1600, 1600, 1600), 1600, 1600, "exact edge unchanged");
        checkSize(PhotoParts.scaledSize(2000, 1000, 1600), 1600, 800, "2000x1000 -> 1600");
        checkSize(PhotoParts.scaledSize(1000, 2000, 1600), 800, 1600, "1000x2000 -> 1600");
        checkSize(PhotoParts.scaledSize(100000, 1, 1600), 1600, 1, "extreme wide keeps 1px height");
        checkSize(PhotoParts.scaledSize(1, 100000, 1600), 1, 1600, "extreme tall keeps 1px width");
        checkSize(PhotoParts.scaledSize(1, 1, 1600), 1, 1, "1x1");
        checkSize(PhotoParts.scaledSize(4000, 3000, 256), 256, 192, "preview 256");
        checkSize(PhotoParts.scaledSize(3000, 4000, 256), 192, 256, "preview 256 tall");
        checkSize(PhotoParts.scaledSize(5000, 3, 1600), 1600, 1, "tiny height rounds to 1");
        checkSize(PhotoParts.scaledSize(100, 50, 0), 1, 1, "non-positive edge clamped to 1");
        checkSize(PhotoParts.scaledSize(0, 0, 1600), 1, 1, "non-positive dims clamped to 1");
    }

    private static void checkSize(int[] actual, int w, int h, String message) {
        check(actual != null && actual.length == 2 && actual[0] == w && actual[1] == h,
                message + ": expected " + w + "x" + h + " got "
                        + (actual == null ? "null" : actual[0] + "x" + actual[1]));
    }

    private static void testShrinkSize() {
        checkSize(PhotoParts.shrinkSize(1600, 1200), 1280, 960, "1600x1200 shrink");
        checkSize(PhotoParts.shrinkSize(100, 100), 80, 80, "100x100 shrink");
        checkSize(PhotoParts.shrinkSize(3, 1), 2, 1, "3x1 shrink");
        checkSize(PhotoParts.shrinkSize(2, 2), 1, 1, "2x2 shrink");
        checkSize(PhotoParts.shrinkSize(1, 1), 1, 1, "1x1 stays 1x1");

        int w = 1600;
        int h = 1200;
        int steps = 0;
        while (w > 1 || h > 1) {
            int[] next = PhotoParts.shrinkSize(w, h);
            check(next[0] >= 1 && next[1] >= 1, "shrink stays >= 1");
            check(next[0] <= w && next[1] <= h && (next[0] < w || next[1] < h),
                    "shrink strictly decreases at " + w + "x" + h);
            w = next[0];
            h = next[1];
            steps++;
            if (steps > 100) break;
        }
        check(w == 1 && h == 1 && steps <= 40, "converges to 1x1 in " + steps + " steps");
    }

    // ---------- 落盘 ----------

    private static void testWritePhoto() throws Exception {
        Path tmp = Files.createTempDirectory("photoparts-write-");
        File dir = tmp.toFile();
        try {
            byte[] data = new byte[1234];
            for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 31);

            String first = PhotoParts.writePhoto(dir, data);
            check(PhotoParts.isValidPhotoName(first), "writePhoto returns canonical UUID.jpg: " + first);
            File firstFile = new File(dir, first);
            check(firstFile.isFile(), "written file exists");
            check(Arrays.equals(Files.readAllBytes(firstFile.toPath()), data), "written bytes match");
            check(dir.list() != null && dir.list().length == 1, "no temp file left behind");
            File resolvedExisting = PhotoParts.resolvePhotoFile(dir, first);
            check(resolvedExisting.isFile() && resolvedExisting.getName().equals(first),
                    "resolve accepts existing regular photo inside photos dir");

            String second = PhotoParts.writePhoto(dir, new byte[]{1, 2, 3});
            check(PhotoParts.isValidPhotoName(second) && !second.equals(first),
                    "second name is unique UUID.jpg");
            check(new File(dir, second).isFile(), "second file exists");
            check(dir.list() != null && dir.list().length == 2, "two files, no temp leftovers");

            String boundary = PhotoParts.writePhoto(dir, new byte[PhotoParts.MAX_OUTPUT_BYTES]);
            check(new File(dir, boundary).isFile(), "accepts exactly MAX_OUTPUT_BYTES");
            check(dir.list() != null && dir.list().length == 3, "three files after boundary write");

            byte[] tooBig = new byte[PhotoParts.MAX_OUTPUT_BYTES + 1];
            expectIOException(() -> PhotoParts.writePhoto(dir, tooBig), "rejects oversize output");
            expectIOException(() -> PhotoParts.writePhoto(dir, new byte[0]), "rejects empty output");
            expectIOException(() -> PhotoParts.writePhoto(dir, null), "rejects null output");
            expectIOException(() -> PhotoParts.writePhoto(new File(dir, "missing"), data),
                    "rejects missing dir");
            expectIOException(() -> PhotoParts.writePhoto(null, data), "rejects null dir");
            check(dir.list() != null && dir.list().length == 3, "failed writes leave no temp files");
        } finally {
            deleteRecursively(dir);
        }
    }

    // ---------- 工具 ----------

    private static String describe(String value) {
        if (value == null) return "null";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private static void deleteRecursively(File file) {
        if (file == null) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
