package com.qingchat.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.FrameLayout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 圆形账号头像：
 * 1. 用户本地设置的自定义头像（SharedPreferences 只保存 PhotoParts 的 "UUID.jpg" 文件名）；
 * 2. 已登录账号已验证 ID token 中的标准 picture 声明（仅在内存中读取并校验 subject）；
 * 3. 按昵称或账号首字母生成的有区分度柔和渐变圆形头像。
 *
 * 安全与线程约束：
 * - 不修改 Models.Account，不写任何日志，不持久化或展示令牌、邮箱、URL 与原始声明；
 * - 网络下载只允许白名单内的 HTTPS 公开头像域名，不跟随重定向，不携带 Authorization/Cookie/Referer，
 *   限制下载字节数与解码尺寸，只对 picture 声明下载，绝不从账号标识拼接 URL；
 * - 图片解码、重采样与网络请求都在后台线程执行，仅在内存中做 LRU 缓存，同账号重复 bind 不重复下载；
 * - 视图父层按 40dp 摆放；本类默认也给 40dp，但会随实际尺寸自适应绘制。
 */
final class AccountPortrait extends FrameLayout {

    // ---------- 常量 ----------

    static final String PREFS_NAME = "account_portraits_v1";
    static final int TARGET_EDGE = 256;
    static final int MAX_AVATAR_BYTES = 512 * 1024;
    static final int MAX_SOURCE_DIMENSION = 4096;
    static final int MAX_SOURCE_PIXELS = 4_000_000;
    static final int MAX_DECODED_PIXELS = 1_000_000;
    static final int MAX_AVATAR_URL_CHARS = 2048;

    private static final String PREF_PREFIX = "custom_";
    private static final String LOCAL_PREFIX = "L:";
    private static final String NET_PREFIX = "N:";

    private static final String DESC_PREFIX = "账号头像，";
    private static final String SOURCE_LOCAL = "本地";
    private static final String SOURCE_ACCOUNT = "账号";
    private static final String SOURCE_INITIAL = "首字";

    private static final int MAX_ID_TOKEN_CHARS = 32 * 1024;
    private static final int MAX_PAYLOAD_B64_CHARS = 16 * 1024;
    private static final int MAX_PAYLOAD_BYTES = 12 * 1024;
    private static final int MAX_PAYLOAD_CHARS = 12 * 1024;
    private static final int MAX_JSON_DEPTH = 32;

    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 8_000;
    private static final String USER_AGENT = "QingChat/1.3 (Android; avatar)";

    private static final long NETWORK_FAILURE_COOLDOWN_MS = 5L * 60L * 1000L;
    private static final long LOCAL_FAILURE_COOLDOWN_MS = 60L * 1000L;
    private static final int MAX_FAILURE_ENTRIES = 64;

    private static final int MAX_CACHE_BYTES = 8 * 1024 * 1024;
    private static final int MIN_CACHE_BYTES = 2 * 1024 * 1024;

    /**
     * 受信的公开头像图片域名白名单（精确匹配主机名）：
     * - OpenAI / Auth0 公开头像源：cdn.auth0.com、s.gravatar.com、secure.gravatar.com、cdn.openai.com、cdn.oaistatic.com
     * - Google 公开头像源：lh1~lh6.googleusercontent.com
     * - Microsoft 公开头像源：graph.microsoft.com、storage.live.com
     * - Apple 公开图片源：appleid.cdn-apple.com、is1~is5-ssl.mzstatic.com
     * 其它任何域名（包括第三方跟踪资源）一律拒绝。
     */
    private static final Set<String> TRUSTED_AVATAR_HOSTS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "cdn.auth0.com",
                    "s.gravatar.com",
                    "secure.gravatar.com",
                    "cdn.openai.com",
                    "cdn.oaistatic.com",
                    "lh1.googleusercontent.com",
                    "lh2.googleusercontent.com",
                    "lh3.googleusercontent.com",
                    "lh4.googleusercontent.com",
                    "lh5.googleusercontent.com",
                    "lh6.googleusercontent.com",
                    "graph.microsoft.com",
                    "storage.live.com",
                    "appleid.cdn-apple.com",
                    "is1-ssl.mzstatic.com",
                    "is2-ssl.mzstatic.com",
                    "is3-ssl.mzstatic.com",
                    "is4-ssl.mzstatic.com",
                    "is5-ssl.mzstatic.com"
            )));

    /** 柔和渐变配色：{起始色, 结束色, 文字/图形色}。 */
    private static final int[][] PALETTE = {
            {0xFFE3EEFF, 0xFFB7D0FF, 0xFF24407A}, // 蓝
            {0xFFEEE4FF, 0xFFCDB8FF, 0xFF46307F}, // 紫
            {0xFFFFE4EF, 0xFFFFBDD4, 0xFF8A2C55}, // 粉
            {0xFFFFEAD2, 0xFFFFCB99, 0xFF854812}, // 橙
            {0xFFDFF5E8, 0xFFB0E6C8, 0xFF1F6A47}, // 绿
            {0xFFD9F4F6, 0xFFA6E2E8, 0xFF165C64}, // 青
            {0xFFFFF6D2, 0xFFFFE38C, 0xFF755600}, // 黄
            {0xFFFFE5E0, 0xFFFFBCB2, 0xFF8A2F23}, // 红
            {0xFFE3E7FF, 0xFFB9C4FF, 0xFF2F3B85}, // 靛
            {0xFFE2F4E3, 0xFFB4E0B9, 0xFF2C6834}  // 青绿
    };
    private static final int[] NEUTRAL_COLORS = {0xFFF0F2F5, 0xFFDDE2E9, 0xFF7C8797};

    // ---------- 静态缓存与调度（全部懒加载，静态初始化不触碰 Android API） ----------

    private static final Object LOAD_LOCK = new Object();
    private static final Object FAILURE_LOCK = new Object();
    private static final List<WeakReference<AccountPortrait>> BOUND_VIEWS = new ArrayList<>();
    private static final Map<String, Long> FAILED_AT = new HashMap<>();
    private static final Map<String, List<WeakReference<AccountPortrait>>> WAITERS = new HashMap<>();
    private static final Set<String> IN_FLIGHT = new HashSet<>();

    private static volatile LruCache<String, Bitmap> bitmapCache;
    private static volatile Handler mainHandler;
    private static volatile ExecutorService executor;

    // ---------- 视图状态 ----------

    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bodyRect = new RectF();

    private BitmapShader bitmapShader;
    private Bitmap shaderSource;
    private int shaderDiameter = -1;
    private int shaderCx;
    private int shaderCy;

    private LinearGradient fillShader;
    private int fillIndex = Integer.MIN_VALUE;
    private int fillDiameter = -1;
    private int fillCx;
    private int fillCy;

    private Bitmap shownBitmap;
    private String shownCacheKey = "";
    private String shownSource = SOURCE_INITIAL;
    private String boundKey = "";
    private String pendingCacheKey = "";
    private String initialText = "";
    private int gradientIndex = 0;
    private boolean neutral = true;

    /** 当前账号在内存中的昵称首字与 picture 声明；不落盘、不打印、离开窗口即清理。 */
    private IdentityClaims currentIdentity;

    // ---------- 构造与公开接口 ----------

    AccountPortrait(Context ctx) {
        super(ctx);
        setWillNotDraw(false);
        setContentDescription(DESC_PREFIX + SOURCE_INITIAL);
        float density = ctx.getResources().getDisplayMetrics().density;
        int defaultSize = Math.max(1, Math.round(40f * density));
        setLayoutParams(new LayoutParams(defaultSize, defaultSize));

        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        glyphPaint.setStyle(Paint.Style.FILL);
    }

    /**
     * 绑定账号并解析头像来源。只读取 account 的字段，不修改账号数据。
     * account 为 null 或 key 为空时显示中性占位头像。
     */
    void bind(final Models.Account account) {
        if (!isMainThread()) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    bind(account);
                }
            });
            return;
        }
        if (account == null || account.key == null || account.key.isEmpty()) {
            boundKey = "";
            currentIdentity = null;
            pendingCacheKey = "";
            showNeutral();
            return;
        }
        final String key = account.key;
        boundKey = key;
        // 仅在内存中从已登录账号的 idToken 读取 name/picture，并校验 sub 与账号 subject 一致。
        final IdentityClaims claims = readIdentityClaims(account.idToken, account.subject);
        currentIdentity = claims;
        final String initialSource = (claims != null && !claims.name.isEmpty())
                ? claims.name : account.displayLabel();
        initialText = initialOf(initialSource);
        gradientIndex = paletteIndexFor(key);
        neutral = false;
        registerBoundView(this);
        applyPreferredAvatar();
    }

    /**
     * 设置或还原某个账号的自定义头像。
     * - fileName 为空字符串（或 null）时删除映射并清理旧私有副本，还原为默认头像；
     * - fileName 必须是 PhotoParts 生成的 "UUID.jpg"，否则忽略本次调用；
     * - 切换时清理旧自定义头像的私有副本（PhotoParts.delete）与内存缓存。
     */
    static void setCustom(Context ctx, String accountKey, String fileName) {
        if (ctx == null || accountKey == null || accountKey.isEmpty()) return;
        final String normalized = fileName == null ? "" : fileName;
        if (!normalized.isEmpty() && !PhotoParts.isValidPhotoName(normalized)) return;
        final Context appCtx = appContext(ctx);
        if (appCtx == null) return;
        SharedPreferences prefs;
        try {
            prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        } catch (RuntimeException e) {
            return;
        }
        final String prefKey = customPrefKey(accountKey);
        String old;
        try {
            old = prefs.getString(prefKey, "");
        } catch (RuntimeException e) {
            old = "";
        }
        if (old == null) old = "";
        boolean changed = false;
        if (normalized.isEmpty()) {
            if (!old.isEmpty()) {
                prefs.edit().remove(prefKey).apply();
                clearLocalState(old);
                PhotoParts.delete(appCtx, old);
                changed = true;
            }
        } else if (!normalized.equals(old)) {
            prefs.edit().putString(prefKey, normalized).apply();
            clearLocalState(normalized);
            if (!old.isEmpty()) {
                clearLocalState(old);
                PhotoParts.delete(appCtx, old);
            }
            changed = true;
        }
        if (changed) notifyCustomChanged(accountKey);
    }

    // ---------- 绑定后的解析流程（主线程） ----------

    private void applyPreferredAvatar() {
        if (boundKey.isEmpty()) return;
        pendingCacheKey = "";
        final Context appCtx = appContext(getContext());
        final String customFile = readCustomPref(appCtx, boundKey);
        if (PhotoParts.isValidPhotoName(customFile)) {
            final String localKey = LOCAL_PREFIX + customFile;
            if (localKey.equals(shownCacheKey) && shownBitmap != null) return;
            Bitmap cached = cacheGet(localKey);
            if (cached != null) {
                showBitmap(localKey, cached);
                return;
            }
            if (!isRecentlyFailed(localKey)) {
                showInitial();
                requestAsync(localKey, new BitmapLoader() {
                    @Override
                    public Bitmap load() {
                        return loadLocalAvatar(appCtx, customFile, TARGET_EDGE);
                    }
                });
                return;
            }
        }
        resolveAccountPictureOrInitial();
    }

    private void resolveAccountPictureOrInitial() {
        final IdentityClaims claims = currentIdentity;
        final String netKey = networkKeyFor(claims);
        if (netKey == null) {
            showInitial();
            return;
        }
        if (netKey.equals(shownCacheKey) && shownBitmap != null) return;
        Bitmap cached = cacheGet(netKey);
        if (cached != null) {
            showBitmap(netKey, cached);
            return;
        }
        if (isRecentlyFailed(netKey)) {
            showInitial();
            return;
        }
        showInitial();
        final String url = claims.picture;
        final Context appCtx = appContext(getContext());
        requestAsync(netKey, new BitmapLoader() {
            @Override
            public Bitmap load() {
                return downloadAvatar(appCtx, url, TARGET_EDGE);
            }
        });
    }

    private void refreshCustom() {
        if (!isMainThread()) {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    refreshCustom();
                }
            });
            return;
        }
        if (boundKey.isEmpty()) return;
        applyPreferredAvatar();
    }

    private void onBitmapLoaded(String cacheKey, Bitmap bitmap) {
        if (!isMainThread()) {
            final String key = cacheKey;
            final Bitmap bmp = bitmap;
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    onBitmapLoaded(key, bmp);
                }
            });
            return;
        }
        if (!cacheKey.equals(pendingCacheKey)) return;
        pendingCacheKey = "";
        if (bitmap != null && !bitmap.isRecycled()) {
            showBitmap(cacheKey, bitmap);
        } else if (cacheKey.startsWith(LOCAL_PREFIX)) {
            // 本地副本不可用：按“账号 picture → 首字”继续回退。
            resolveAccountPictureOrInitial();
        } else {
            showInitial();
        }
    }

    // ---------- 视图状态切换与绘制 ----------

    private void showBitmap(String cacheKey, Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            showInitial();
            return;
        }
        shownBitmap = bitmap;
        shownCacheKey = cacheKey;
        neutral = false;
        shownSource = cacheKey.startsWith(LOCAL_PREFIX) ? SOURCE_LOCAL : SOURCE_ACCOUNT;
        setContentDescription(DESC_PREFIX + shownSource);
        invalidate();
    }

    private void showInitial() {
        shownBitmap = null;
        shownCacheKey = "";
        bitmapShader = null;
        shaderSource = null;
        shownSource = SOURCE_INITIAL;
        setContentDescription(DESC_PREFIX + SOURCE_INITIAL);
        invalidate();
    }

    private void showNeutral() {
        shownBitmap = null;
        shownCacheKey = "";
        bitmapShader = null;
        shaderSource = null;
        initialText = "";
        gradientIndex = 0;
        neutral = true;
        shownSource = SOURCE_INITIAL;
        setContentDescription(DESC_PREFIX + SOURCE_INITIAL);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f;
        float cy = h / 2f;
        float radius = Math.min(w, h) / 2f;
        if (radius <= 0f) return;
        Bitmap bmp = shownBitmap;
        if (bmp != null && !bmp.isRecycled()) {
            drawBitmapCircle(canvas, cx, cy, radius, bmp);
        } else {
            drawFallbackCircle(canvas, cx, cy, radius);
        }
    }

    private void drawBitmapCircle(Canvas canvas, float cx, float cy, float radius, Bitmap bmp) {
        int d = Math.round(radius * 2f);
        if (d <= 0) return;
        int icx = Math.round(cx);
        int icy = Math.round(cy);
        if (bitmapShader == null || shaderSource != bmp || shaderDiameter != d
                || shaderCx != icx || shaderCy != icy) {
            BitmapShader shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            float side = Math.max(1f, Math.min(bw, bh));
            float scale = d / side;
            float left = cx - d / 2f;
            float top = cy - d / 2f;
            m.setScale(scale, scale);
            m.postTranslate(left + (d - bw * scale) / 2f, top + (d - bh * scale) / 2f);
            shader.setLocalMatrix(m);
            bitmapShader = shader;
            shaderSource = bmp;
            shaderDiameter = d;
            shaderCx = icx;
            shaderCy = icy;
        }
        bitmapPaint.setShader(bitmapShader);
        canvas.drawCircle(cx, cy, radius, bitmapPaint);
    }

    private void drawFallbackCircle(Canvas canvas, float cx, float cy, float radius) {
        int idx = neutral ? -1 : gradientIndex;
        int[] colors = (idx >= 0 && idx < PALETTE.length) ? PALETTE[idx] : NEUTRAL_COLORS;
        int d = Math.round(radius * 2f);
        int icx = Math.round(cx);
        int icy = Math.round(cy);
        if (fillShader == null || fillIndex != idx || fillDiameter != d
                || fillCx != icx || fillCy != icy) {
            fillShader = new LinearGradient(cx - radius, cy - radius, cx + radius, cy + radius,
                    colors[0], colors[1], Shader.TileMode.CLAMP);
            fillIndex = idx;
            fillDiameter = d;
            fillCx = icx;
            fillCy = icy;
        }
        fillPaint.setShader(fillShader);
        canvas.drawCircle(cx, cy, radius, fillPaint);

        String text = neutral ? "" : initialText;
        if (text != null && !text.isEmpty()) {
            textPaint.setColor(colors[2]);
            textPaint.setTextSize(radius * 0.88f);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float baseline = cy - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(text, cx, baseline, textPaint);
        } else {
            glyphPaint.setColor(neutral ? NEUTRAL_COLORS[2] : colors[2]);
            canvas.drawCircle(cx, cy - radius * 0.16f, radius * 0.26f, glyphPaint);
            bodyRect.set(cx - radius * 0.46f, cy + radius * 0.20f, cx + radius * 0.46f, cy + radius);
            canvas.drawOval(bodyRect, glyphPaint);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        // 离开窗口后不再接收旧请求结果，并清理内存中的声明副本。
        pendingCacheKey = "";
        currentIdentity = null;
    }

    // ---------- 后台加载调度 ----------

    private interface BitmapLoader {
        Bitmap load();
    }

    private void requestAsync(final String cacheKey, final BitmapLoader loader) {
        pendingCacheKey = cacheKey;
        boolean start = false;
        synchronized (LOAD_LOCK) {
            List<WeakReference<AccountPortrait>> list = WAITERS.get(cacheKey);
            if (list == null) {
                list = new ArrayList<>();
                WAITERS.put(cacheKey, list);
            }
            boolean present = false;
            for (int i = list.size() - 1; i >= 0; i--) {
                AccountPortrait v = list.get(i).get();
                if (v == null) {
                    list.remove(i);
                } else if (v == this) {
                    present = true;
                    break;
                }
            }
            if (!present) list.add(new WeakReference<>(this));
            if (!IN_FLIGHT.contains(cacheKey)) {
                IN_FLIGHT.add(cacheKey);
                start = true;
            }
        }
        if (start) {
            executor().execute(new Runnable() {
                @Override
                public void run() {
                    runLoad(cacheKey, loader);
                }
            });
        }
    }

    private static void runLoad(String cacheKey, BitmapLoader loader) {
        Bitmap result = null;
        try {
            result = loader.load();
        } catch (Throwable ignored) {
            result = null;
        }
        if (result != null && result.isRecycled()) result = null;
        List<WeakReference<AccountPortrait>> waiters;
        synchronized (LOAD_LOCK) {
            IN_FLIGHT.remove(cacheKey);
            waiters = WAITERS.remove(cacheKey);
            if (result != null) {
                cachePut(cacheKey, result);
                synchronized (FAILURE_LOCK) {
                    FAILED_AT.remove(cacheKey);
                }
            } else {
                markFailed(cacheKey);
            }
        }
        final Bitmap delivered = result;
        final List<WeakReference<AccountPortrait>> targets = waiters;
        if (targets == null || targets.isEmpty()) return;
        runOnMain(new Runnable() {
            @Override
            public void run() {
                for (WeakReference<AccountPortrait> ref : targets) {
                    AccountPortrait v = ref.get();
                    if (v != null) v.onBitmapLoaded(cacheKey, delivered);
                }
            }
        });
    }

    private static void markFailed(String cacheKey) {
        long now = nowMs();
        synchronized (FAILURE_LOCK) {
            if (FAILED_AT.size() >= MAX_FAILURE_ENTRIES) FAILED_AT.clear();
            FAILED_AT.put(cacheKey, now);
        }
    }

    private static boolean isRecentlyFailed(String cacheKey) {
        long cooldown = cacheKey.startsWith(LOCAL_PREFIX)
                ? LOCAL_FAILURE_COOLDOWN_MS : NETWORK_FAILURE_COOLDOWN_MS;
        synchronized (FAILURE_LOCK) {
            Long at = FAILED_AT.get(cacheKey);
            if (at == null) return false;
            long elapsed = nowMs() - at;
            if (elapsed >= 0 && elapsed < cooldown) return true;
            FAILED_AT.remove(cacheKey);
            return false;
        }
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private static LruCache<String, Bitmap> cache() {
        LruCache<String, Bitmap> c = bitmapCache;
        if (c != null) return c;
        synchronized (LOAD_LOCK) {
            if (bitmapCache == null) {
                long max = Runtime.getRuntime().maxMemory();
                int size = (int) Math.max(MIN_CACHE_BYTES,
                        Math.min(MAX_CACHE_BYTES, max / 16L));
                bitmapCache = new LruCache<String, Bitmap>(size) {
                    @Override
                    protected int sizeOf(String key, Bitmap value) {
                        return value == null ? 0 : value.getByteCount();
                    }
                };
            }
            return bitmapCache;
        }
    }

    private static Bitmap cacheGet(String key) {
        if (key == null || key.isEmpty()) return null;
        try {
            LruCache<String, Bitmap> c = cache();
            Bitmap b = c.get(key);
            if (b != null && b.isRecycled()) {
                c.remove(key);
                return null;
            }
            return b;
        } catch (RuntimeException e) {
            return null;
        } catch (OutOfMemoryError e) {
            return null;
        }
    }

    private static void cachePut(String key, Bitmap bitmap) {
        if (key == null || key.isEmpty() || bitmap == null) return;
        try {
            cache().put(key, bitmap);
        } catch (RuntimeException ignored) {
        }
    }

    private static void cacheRemove(String key) {
        LruCache<String, Bitmap> c = bitmapCache;
        if (c == null || key == null || key.isEmpty()) return;
        try {
            c.remove(key);
        } catch (RuntimeException ignored) {
        }
    }

    private static ExecutorService executor() {
        ExecutorService e = executor;
        if (e != null) return e;
        synchronized (LOAD_LOCK) {
            if (executor == null) {
                executor = Executors.newFixedThreadPool(2, r -> {
                    Thread t = new Thread(r, "AccountPortrait");
                    t.setDaemon(true);
                    return t;
                });
            }
            return executor;
        }
    }

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h != null) return h;
        synchronized (LOAD_LOCK) {
            if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
            return mainHandler;
        }
    }

    private static boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    private static void runOnMain(Runnable action) {
        if (action == null) return;
        if (isMainThread()) {
            action.run();
        } else {
            mainHandler().post(action);
        }
    }

    // ---------- 自定义头像偏好与通知 ----------

    private static Context appContext(Context ctx) {
        if (ctx == null) return null;
        try {
            Context app = ctx.getApplicationContext();
            return app != null ? app : ctx;
        } catch (RuntimeException e) {
            return ctx;
        }
    }

    /** 偏好键：对账号 key 再做一次 SHA-256，偏好文件里不出现原始账号标识。 */
    static String customPrefKey(String accountKey) {
        return PREF_PREFIX + sha256Hex(accountKey == null ? "" : accountKey);
    }

    private static String readCustomPref(Context appCtx, String accountKey) {
        if (appCtx == null || accountKey == null || accountKey.isEmpty()) return "";
        try {
            SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String value = prefs.getString(customPrefKey(accountKey), "");
            return value == null ? "" : value;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static void clearLocalState(String fileName) {
        if (fileName == null || fileName.isEmpty()) return;
        String key = LOCAL_PREFIX + fileName;
        cacheRemove(key);
        synchronized (FAILURE_LOCK) {
            FAILED_AT.remove(key);
        }
    }

    private static void registerBoundView(AccountPortrait view) {
        if (view == null) return;
        synchronized (BOUND_VIEWS) {
            for (int i = BOUND_VIEWS.size() - 1; i >= 0; i--) {
                AccountPortrait v = BOUND_VIEWS.get(i).get();
                if (v == null) {
                    BOUND_VIEWS.remove(i);
                } else if (v == view) {
                    return;
                }
            }
            BOUND_VIEWS.add(new WeakReference<>(view));
        }
    }

    private static void notifyCustomChanged(final String accountKey) {
        List<WeakReference<AccountPortrait>> snapshot;
        synchronized (BOUND_VIEWS) {
            if (BOUND_VIEWS.isEmpty()) return;
            snapshot = new ArrayList<>(BOUND_VIEWS);
        }
        runOnMain(new Runnable() {
            @Override
            public void run() {
                for (WeakReference<AccountPortrait> ref : snapshot) {
                    AccountPortrait v = ref.get();
                    if (v != null && accountKey.equals(v.boundKey)) v.refreshCustom();
                }
            }
        });
    }

    // ---------- 本地自定义头像读取（后台线程） ----------

    private static Bitmap loadLocalAvatar(Context appCtx, String fileName, int targetEdge) {
        if (appCtx == null || !PhotoParts.isValidPhotoName(fileName)) return null;
        Bitmap preview = null;
        try {
            preview = PhotoParts.preview(appCtx, fileName, targetEdge);
            if (preview == null) return null;
            Bitmap square = squareAvatar(preview, targetEdge);
            if (square == null) return null;
            if (square != preview) preview.recycle();
            preview = null;
            return square;
        } catch (OutOfMemoryError e) {
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (preview != null && !preview.isRecycled()) preview.recycle();
        }
    }

    // ---------- 网络头像下载（后台线程，仅白名单 HTTPS，无重定向、无凭据） ----------

    private static String networkKeyFor(IdentityClaims claims) {
        if (claims == null || claims.picture.isEmpty()) return null;
        if (!isTrustedAvatarUrl(claims.picture)) return null;
        return NET_PREFIX + sha256Hex(claims.picture);
    }

    private static Bitmap downloadAvatar(Context appCtx, String url, int targetEdge) {
        if (appCtx == null || !isTrustedAvatarUrl(url)) return null;
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL u = new URL(url);
            if (!"https".equalsIgnoreCase(u.getProtocol())) return null;
            String host = u.getHost();
            if (host == null) return null;
            if (!TRUSTED_AVATAR_HOSTS.contains(host.toLowerCase(Locale.ROOT))) return null;
            int port = u.getPort();
            if (port != -1 && port != 443) return null;

            // 头像来自公开 CDN，直接 HTTPS 连接；不携带任何账号授权信息、Cookie 或 Referer。
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "image/*");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("User-Agent", USER_AGENT);

            int status = conn.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) return null;
            long declared = conn.getContentLengthLong();
            if (declared > MAX_AVATAR_BYTES) return null;
            String contentType = conn.getContentType();
            if (contentType != null && !contentType.trim().isEmpty()) {
                String mime = contentType.trim().toLowerCase(Locale.ROOT);
                int semi = mime.indexOf(';');
                if (semi >= 0) mime = mime.substring(0, semi).trim();
                if (!mime.startsWith("image/")) return null;
            }
            in = conn.getInputStream();
            if (in == null) return null;
            byte[] data = readBounded(in, MAX_AVATAR_BYTES);
            if (data == null || data.length == 0) return null;
            return decodeAvatarBytes(data, targetEdge);
        } catch (OutOfMemoryError e) {
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (conn != null) conn.disconnect();
        }
    }

    /** 读取至多 maxBytes 字节；超过上限直接放弃，防止超大响应体占用内存。 */
    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
        byte[] buf = new byte[8 * 1024];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n == 0) continue;
            if (n > maxBytes - total) return null;
            out.write(buf, 0, n);
            total += n;
        }
        return out.toByteArray();
    }

    private static Bitmap decodeAvatarBytes(byte[] data, int targetEdge) {
        if (data == null || data.length == 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            int srcW = bounds.outWidth;
            int srcH = bounds.outHeight;
            if (srcW <= 0 || srcH <= 0) return null;
            if (!isImageMime(bounds.outMimeType)) return null;
            if (srcW > MAX_SOURCE_DIMENSION || srcH > MAX_SOURCE_DIMENSION) return null;
            if ((long) srcW * (long) srcH > MAX_SOURCE_PIXELS) return null;

            int sample = PhotoParts.computeSampleSize(srcW, srcH, targetEdge, MAX_DECODED_PIXELS);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inScaled = false;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap decoded = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            if (decoded == null) return null;
            Bitmap square;
            try {
                square = squareAvatar(decoded, targetEdge);
            } catch (OutOfMemoryError e) {
                decoded.recycle();
                return null;
            } catch (RuntimeException e) {
                decoded.recycle();
                return null;
            }
            if (square == null) {
                decoded.recycle();
                return null;
            }
            if (square != decoded) decoded.recycle();
            return square;
        } catch (OutOfMemoryError e) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isImageMime(String mime) {
        return mime != null && mime.toLowerCase(Locale.ROOT).startsWith("image/");
    }

    /** 居中裁成正方形并只缩小不放大，长边不超过 edge。 */
    private static Bitmap squareAvatar(Bitmap src, int edge) {
        if (src == null) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return null;
        int side = Math.min(w, h);
        int sx = (w - side) / 2;
        int sy = (h - side) / 2;
        int outSide = Math.min(side, Math.max(1, edge));
        boolean needsCrop = sx != 0 || sy != 0 || side != w || side != h;
        if (!needsCrop && outSide == side) return src;
        Matrix m = new Matrix();
        float scale = (float) outSide / (float) side;
        m.setScale(scale, scale);
        return Bitmap.createBitmap(src, sx, sy, side, side, m, true);
    }

    // ---------- 纯逻辑辅助方法（包内可见，便于离线单测） ----------

    /**
     * 校验 picture 声明是否为受信的 HTTPS 公开头像 URL：
     * 精确匹配白名单主机、禁止用户信息/非 443 端口/片段/空白与控制字符。
     */
    static boolean isTrustedAvatarUrl(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_AVATAR_URL_CHARS) return false;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch <= 0x20 || ch >= 0x7f) return false;
        }
        URI uri;
        try {
            uri = new URI(raw);
        } catch (Exception e) {
            return false;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
        if (uri.isOpaque()) return false;
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) return false;
        String rawAuthority = uri.getRawAuthority();
        if (rawAuthority == null || rawAuthority.indexOf('@') >= 0) return false;
        if (uri.getRawFragment() != null) return false;
        int port = uri.getPort();
        if (port != -1 && port != 443) return false;
        String host = uri.getHost();
        if (host == null || host.isEmpty()) return false;
        if (!TRUSTED_AVATAR_HOSTS.contains(host.toLowerCase(Locale.ROOT))) return false;
        String path = uri.getRawPath();
        return path != null && !path.isEmpty() && !"/".equals(path);
    }

    /** 取昵称/账号名首字：优先首个字母或数字（拉丁字母转大写），否则取首个非空白符号。 */
    static String initialOf(String source) {
        if (source == null) return "";
        String firstOther = "";
        for (int i = 0; i < source.length(); ) {
            int cp = source.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp)) {
                continue;
            }
            if (Character.isLetterOrDigit(cp)) {
                return new String(Character.toChars(Character.toUpperCase(cp)));
            }
            if (firstOther.isEmpty()) firstOther = new String(Character.toChars(cp));
        }
        return firstOther;
    }

    /** 按账号 key 稳定映射到柔和渐变配色索引，使不同账号有区分度。 */
    static int paletteIndexFor(String key) {
        if (key == null || key.isEmpty()) return 0;
        int h = 0x811c9dc5;
        for (int i = 0; i < key.length(); i++) {
            h ^= key.charAt(i);
            h *= 0x01000193;
        }
        return (h & 0x7fffffff) % PALETTE.length;
    }

    /** 返回该账号的 {起始色, 结束色, 文字色} 副本。 */
    static int[] gradientColorsFor(String key) {
        return PALETTE[paletteIndexFor(key)].clone();
    }

    static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xf, 16));
                sb.append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 仅内存使用的身份声明：name 与 picture 均来自已验证 idToken 且 sub 已与账号 subject 核对。 */
    static final class IdentityClaims {
        final String name;
        final String picture;

        IdentityClaims(String name, String picture) {
            this.name = name == null ? "" : name;
            this.picture = picture == null ? "" : picture;
        }
    }

    /**
     * 从已登录账号的 idToken 中读取标准 name/picture 声明：
     * 只做载荷解析与 subject 核对（与 account.subject 必须一致），不校验签名、不输出原始声明。
     * 结构非法、载荷超限或 subject 不一致时返回 null。
     */
    static IdentityClaims readIdentityClaims(String idToken, String expectedSubject) {
        if (idToken == null || idToken.isEmpty() || idToken.length() > MAX_ID_TOKEN_CHARS) return null;
        if (expectedSubject == null || expectedSubject.isEmpty()) return null;
        String[] parts = splitJwt(idToken);
        if (parts == null) return null;
        String payloadB64 = parts[1];
        if (payloadB64.length() > MAX_PAYLOAD_B64_CHARS) return null;
        byte[] payload;
        try {
            payload = Base64.getUrlDecoder().decode(payloadB64);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (payload.length == 0 || payload.length > MAX_PAYLOAD_BYTES) return null;
        String json = new String(payload, StandardCharsets.UTF_8);
        if (json.length() > MAX_PAYLOAD_CHARS) return null;
        return parseIdentityPayload(json, expectedSubject);
    }

    private static String[] splitJwt(String token) {
        int d1 = token.indexOf('.');
        if (d1 <= 0) return null;
        int d2 = token.indexOf('.', d1 + 1);
        if (d2 <= d1 + 1 || d2 >= token.length() - 1) return null;
        if (token.indexOf('.', d2 + 1) >= 0) return null;
        return new String[]{
                token.substring(0, d1),
                token.substring(d1 + 1, d2),
                token.substring(d2 + 1)
        };
    }

    private static IdentityClaims parseIdentityPayload(String json, String expectedSubject) {
        JsonCursor c = new JsonCursor(json);
        c.skipWs();
        if (!c.consume('{')) return null;
        c.skipWs();
        if (c.consume('}')) return null;
        String sub = null;
        String name = "";
        String picture = "";
        while (true) {
            c.skipWs();
            String key = c.readString();
            if (key == null) return null;
            c.skipWs();
            if (!c.consume(':')) return null;
            c.skipWs();
            boolean isSub = "sub".equals(key);
            boolean isName = "name".equals(key);
            boolean isPicture = "picture".equals(key);
            if ((isSub || isName || isPicture) && c.peek() == '"') {
                String value = c.readString();
                if (value == null) return null;
                if (isSub) sub = value;
                else if (isName) name = value;
                else picture = value;
            } else {
                if (!c.skipValue(1)) return null;
                if (isSub) sub = null;
                else if (isName) name = "";
                else if (isPicture) picture = "";
            }
            c.skipWs();
            if (c.consume(',')) continue;
            if (c.consume('}')) break;
            return null;
        }
        c.skipWs();
        if (c.pos != json.length()) return null;
        if (sub == null || sub.isEmpty() || !sub.equals(expectedSubject)) return null;
        return new IdentityClaims(name, picture);
    }

    /** 极简严格 JSON 游标：只解析顶层字符串声明并跳过其它值，限制嵌套深度。 */
    private static final class JsonCursor {
        final String s;
        int pos;

        JsonCursor(String s) {
            this.s = s;
        }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        int peek() {
            return pos < s.length() ? s.charAt(pos) : -1;
        }

        boolean consume(char c) {
            if (pos < s.length() && s.charAt(pos) == c) {
                pos++;
                return true;
            }
            return false;
        }

        String readString() {
            if (!consume('"')) return null;
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c < 0x20) return null;
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (pos >= s.length()) return null;
                char e = s.charAt(pos++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u': {
                        if (pos + 4 > s.length()) return null;
                        int cp = 0;
                        for (int i = 0; i < 4; i++) {
                            int d = hexVal(s.charAt(pos + i));
                            if (d < 0) return null;
                            cp = (cp << 4) | d;
                        }
                        pos += 4;
                        sb.append((char) cp);
                        break;
                    }
                    default:
                        return null;
                }
            }
            return null;
        }

        boolean skipValue(int depth) {
            if (depth > MAX_JSON_DEPTH) return false;
            skipWs();
            int c = peek();
            if (c == '"') return readString() != null;
            if (c == '{') {
                pos++;
                skipWs();
                if (consume('}')) return true;
                while (true) {
                    skipWs();
                    if (readString() == null) return false;
                    skipWs();
                    if (!consume(':')) return false;
                    if (!skipValue(depth + 1)) return false;
                    skipWs();
                    if (consume(',')) continue;
                    if (consume('}')) return true;
                    return false;
                }
            }
            if (c == '[') {
                pos++;
                skipWs();
                if (consume(']')) return true;
                while (true) {
                    if (!skipValue(depth + 1)) return false;
                    skipWs();
                    if (consume(',')) continue;
                    if (consume(']')) return true;
                    return false;
                }
            }
            if (c == 't') return matchLiteral("true");
            if (c == 'f') return matchLiteral("false");
            if (c == 'n') return matchLiteral("null");
            if (c == '-' || (c >= '0' && c <= '9')) return skipNumber();
            return false;
        }

        boolean matchLiteral(String lit) {
            if (!s.startsWith(lit, pos)) return false;
            pos += lit.length();
            return true;
        }

        boolean skipNumber() {
            consume('-');
            int digits = 0;
            while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                pos++;
                digits++;
            }
            if (digits == 0) return false;
            if (consume('.')) {
                int frac = 0;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                    frac++;
                }
                if (frac == 0) return false;
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                int exp = 0;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                    exp++;
                }
                if (exp == 0) return false;
            }
            return true;
        }

        private static int hexVal(char ch) {
            if (ch >= '0' && ch <= '9') return ch - '0';
            if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
            if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
            return -1;
        }
    }
}
