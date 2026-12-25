package com.qingchat.app;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 加号附件面板：
 * 第一排为最近照片横向滚动条（最多 15 张，需媒体权限；未授权时显示可点的授权栏与系统选择器入口），
 * 第二排为拍照 / 相册 / 文件三个动作卡片。
 *
 * 只回传 Uri（image / text），压缩、暂存、预览与发送由调用方负责。
 * 拍照输出优先走本应用私有缓存 + {@link PhotoProvider}（FileProvider 风格，无第三方依赖）；
 * 若 Manifest 未注册 PhotoProvider，API 29+ 退回 MediaStore IS_PENDING，API 26-28 退回缩略图缓存文件。
 * 不会自动申请权限、不会在无权限时查询媒体库、不会自动回调任何 Uri。
 */
final class AttachmentPanel extends LinearLayout {

    interface Listener {
        void image(Uri uri);

        void text(Uri uri);
    }

    // 占用 requestCode 601-604（约定范围 601-609）。
    static final int REQ_NONE = 0;
    static final int REQ_PERMISSION = 601;
    static final int REQ_CAMERA = 602;
    static final int REQ_ALBUM = 603;
    static final int REQ_FILE = 604;

    private static final String PERM_READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES";
    private static final String PERM_READ_MEDIA_VISUAL_USER_SELECTED =
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";

    private static final int MAX_RECENT = 15;
    private static final int THUMB_PX = 360;
    private static final int MAX_PICKED = 9;

    private static final int CAM_NONE = 0;
    private static final int CAM_PROVIDER = 1;
    private static final int CAM_MEDIASTORE = 2;
    private static final int CAM_THUMB = 3;

    // 自适应附件面板几何，单位为 dp。
    private static final float PANEL_HEIGHT_DP = 259.4f;
    private static final float PAD_TOP_DP = 8.6f;
    private static final float PAD_BOTTOM_DP = 53.7f;
    private static final float SIDE_DP = 21.4f;
    private static final float TILE_DP = 85.7f;
    private static final float TILE_GAP_DP = 8.6f;
    private static final float ROW_GAP_DP = 21.4f;
    private static final float ACTION_H_DP = 90f;
    private static final float ACTION_RADIUS_DP = 17f;
    private static final float ACTION_GAP_DP = 8.57f;
    private static final float TILE_RADIUS_DP = 10f;
    private static final float ICON_DP = 24f;
    private static final float LABEL_SP = 20f;

    private static final int COLOR_PANEL = 0xFFFFFFFF;
    private static final int COLOR_CARD = 0xFFF5F5F5;
    private static final int COLOR_PLACEHOLDER = 0xFFF2F3F5;

    private final Activity host;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "attach-io");
        t.setDaemon(true);
        return t;
    });
    private final LruCache<String, Bitmap> thumbCache;

    private FrameLayout stripArea;
    private List<Uri> recentUris;
    private int loadGeneration;
    private boolean disposed;
    private boolean queryDenied;
    private boolean permissionPermanentlyDenied;

    private Uri cameraUri;
    private File cameraFile;
    private int cameraMode = CAM_NONE;

    AttachmentPanel(Activity host, Listener listener) {
        super(host);
        this.host = host;
        this.listener = listener;
        this.thumbCache = new LruCache<String, Bitmap>(16 * 1024) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getByteCount() / 1024);
            }
        };

        setOrientation(VERTICAL);
        setBackgroundColor(COLOR_PANEL);
        setClickable(true);
        setFocusable(false);
        setPadding(0, Ui.dp(host, PAD_TOP_DP), 0, Ui.dp(host, PAD_BOTTOM_DP));
        setMinimumHeight(Ui.dp(host, PANEL_HEIGHT_DP));
        setVisibility(GONE);

        stripArea = new FrameLayout(host);
        addView(stripArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(host, TILE_DP)));

        LinearLayout actions = new LinearLayout(host);
        actions.setOrientation(HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        int side = Ui.dp(host, SIDE_DP);
        actions.setPadding(side, 0, side, 0);
        addAction(actions, R.drawable.attach_camera, "拍照", 0, this::takePhoto);
        addAction(actions, R.drawable.attach_gallery, "相册", 1, this::openAlbumPicker);
        addAction(actions, R.drawable.attach_file, "文件", 2, this::openFilePicker);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(host, ACTION_H_DP));
        actionsLp.topMargin = Ui.dp(host, ROW_GAP_DP);
        addView(actions, actionsLp);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = getDefaultSize(getSuggestedMinimumWidth(), widthMeasureSpec);
        int height = resolveSize(Ui.dp(host, PANEL_HEIGHT_DP), heightMeasureSpec);
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        // 从系统设置/相机/选择器返回时刷新（无权限时不会触发媒体库查询）。
        if (visibility == View.VISIBLE && getVisibility() == View.VISIBLE && !disposed) {
            refreshRecent();
        }
    }

    // ---------------------------------------------------------------------
    // 对外接口
    // ---------------------------------------------------------------------

    void open() {
        if (disposed) return;
        setVisibility(VISIBLE);
        refreshRecent();
    }

    void close() {
        if (getVisibility() != GONE) setVisibility(GONE);
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        loadGeneration++;
        handler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        cleanupCameraPending();
        if (stripArea != null) stripArea.removeAllViews();
        thumbCache.evictAll();
    }

    boolean result(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CAMERA) {
            handleCameraResult(resultCode, data);
            return true;
        }
        if (requestCode == REQ_ALBUM || requestCode == REQ_FILE) {
            handleDocumentResult(requestCode, resultCode, data);
            return true;
        }
        return false;
    }

    void permissions(int requestCode) {
        if (disposed || requestCode != REQ_PERMISSION) return;
        if (hasMediaPermission()) {
            queryDenied = false;
            permissionPermanentlyDenied = false;
            refreshRecent();
        } else {
            queryDenied = false;
            recentUris = null;
            permissionPermanentlyDenied =
                    !host.shouldShowRequestPermissionRationale(primaryMediaPermission());
            renderStrip();
        }
    }

    // ---------------------------------------------------------------------
    // 最近照片 / 权限栏
    // ---------------------------------------------------------------------

    private void refreshRecent() {
        if (disposed) return;
        final int generation = ++loadGeneration;
        if (!hasMediaPermission()) {
            recentUris = null;
            queryDenied = false;
            renderStrip();
            return;
        }
        queryDenied = false;
        final boolean firstLoad = recentUris == null;
        if (firstLoad) renderStrip();
        io.execute(() -> {
            if (PhotoProvider.isAvailable(host)) PhotoProvider.cleanupStale(host);
            List<Uri> found = null;
            boolean denied = false;
            try {
                found = queryRecentUris();
            } catch (SecurityException se) {
                denied = true;
            } catch (Exception e) {
                found = new ArrayList<>();
            }
            final List<Uri> result = found;
            final boolean security = denied;
            handler.post(() -> {
                if (disposed || generation != loadGeneration) return;
                if (security) {
                    queryDenied = true;
                    recentUris = null;
                } else {
                    recentUris = result != null ? result : new ArrayList<>();
                }
                renderStrip();
            });
        });
    }

    private List<Uri> queryRecentUris() {
        List<Uri> out = new ArrayList<>();
        Uri base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String[] projection = {MediaStore.Images.Media._ID};
        String sort = MediaStore.Images.Media.DATE_ADDED + " DESC";
        try (Cursor cursor = host.getContentResolver().query(base, projection, null, null, sort)) {
            if (cursor == null) return out;
            int idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
            while (cursor.moveToNext() && out.size() < MAX_RECENT) {
                out.add(ContentUris.withAppendedId(base, cursor.getLong(idColumn)));
            }
        }
        return out;
    }

    private void renderStrip() {
        if (stripArea == null) return;
        stripArea.removeAllViews();
        if (disposed) return;

        if (!hasMediaPermission() || queryDenied) {
            boolean settings = permissionPermanentlyDenied;
            String title = settings ? "照片权限已关闭" : "开启照片权限";
            String subtitle = settings ? "可在系统设置中重新开启" : "仅用于显示最近照片";
            String primaryLabel = settings ? "去设置" : "去授权";
            Runnable primaryAction = settings ? this::openAppSettings : this::requestMediaPermission;
            stripArea.addView(buildNoticeBar(R.drawable.attach_gallery, title, subtitle,
                    primaryLabel, primaryAction, "系统选择", this::openAlbumPicker));
            return;
        }

        if (recentUris == null) {
            stripArea.addView(buildStripScroller(buildSkeletonRow()), matchParent());
            return;
        }

        if (recentUris.isEmpty()) {
            stripArea.addView(buildNoticeBar(R.drawable.attach_gallery, "暂无最近照片", "可从相册选择图片",
                    "从相册选择", this::openAlbumPicker, null, null));
            return;
        }

        LinearLayout row = new LinearLayout(host);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < recentUris.size(); i++) {
            row.addView(buildPhotoTile(recentUris.get(i), i == 0));
        }
        // Android 14+ 部分授权：末尾提供“选择更多”，走系统选择器，不额外索取权限。
        if (isPartialOnly()) row.addView(buildMoreTile());
        stripArea.addView(buildStripScroller(row), matchParent());
    }

    private FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private HorizontalScrollView buildStripScroller(LinearLayout row) {
        HorizontalScrollView scroller = new HorizontalScrollView(host);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setClipToPadding(false);
        int side = Ui.dp(host, SIDE_DP);
        scroller.setPadding(side, 0, side, 0);
        scroller.addView(row, new HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return scroller;
    }

    private LinearLayout buildSkeletonRow() {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < 4; i++) {
            View tile = new View(host);
            tile.setBackground(Ui.roundRect(host, COLOR_PLACEHOLDER, TILE_RADIUS_DP));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    Ui.dp(host, TILE_DP), Ui.dp(host, TILE_DP));
            if (i > 0) lp.leftMargin = Ui.dp(host, TILE_GAP_DP);
            row.addView(tile, lp);
        }
        return row;
    }

    private View buildPhotoTile(final Uri uri, boolean first) {
        ImageView tile = new ImageView(host);
        tile.setScaleType(ImageView.ScaleType.CENTER_CROP);
        tile.setBackground(Ui.roundRect(host, COLOR_PLACEHOLDER, TILE_RADIUS_DP));
        tile.setClipToOutline(true);
        GradientDrawable mask = Ui.roundRect(host, Color.WHITE, TILE_RADIUS_DP);
        tile.setForeground(new RippleDrawable(ColorStateList.valueOf(0x22000000), null, mask));
        tile.setContentDescription("最近照片");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Ui.dp(host, TILE_DP), Ui.dp(host, TILE_DP));
        if (!first) lp.leftMargin = Ui.dp(host, TILE_GAP_DP);
        tile.setLayoutParams(lp);
        tile.setOnClickListener(v -> deliverImage(uri));

        String key = uri.toString();
        Bitmap cached = thumbCache.get(key);
        if (cached != null) {
            tile.setImageBitmap(cached);
        } else {
            loadThumbnail(uri, key, tile);
        }
        return tile;
    }

    private View buildMoreTile() {
        LinearLayout tile = new LinearLayout(host);
        tile.setOrientation(VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setBackground(Ui.rippleRound(host, COLOR_CARD, TILE_RADIUS_DP));
        tile.setClickable(true);
        tile.setFocusable(true);
        tile.setContentDescription("选择更多照片");

        ImageView icon = new ImageView(host);
        icon.setImageResource(R.drawable.attach_gallery);
        icon.setColorFilter(Color.BLACK);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        tile.addView(icon, new LinearLayout.LayoutParams(Ui.dp(host, 22f), Ui.dp(host, 22f)));

        TextView label = Ui.text(host, "选择更多", 11f, 0xFF1F2328, false);
        label.setSingleLine(true);
        label.setIncludeFontPadding(false);
        label.setGravity(Gravity.CENTER);
        label.setLineSpacing(0f, 1f);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        textLp.topMargin = Ui.dp(host, 4f);
        tile.addView(label, textLp);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Ui.dp(host, TILE_DP), Ui.dp(host, TILE_DP));
        lp.leftMargin = Ui.dp(host, TILE_GAP_DP);
        tile.setLayoutParams(lp);
        tile.setOnClickListener(v -> {
            if (!disposed) openAlbumPicker();
        });
        return tile;
    }

    private void loadThumbnail(final Uri uri, final String key, final ImageView tile) {
        final int generation = loadGeneration;
        io.execute(() -> {
            if (disposed) return;
            Bitmap bitmap = decodeThumbnail(uri);
            if (bitmap == null || disposed) return;
            thumbCache.put(key, bitmap);
            handler.post(() -> {
                if (disposed || generation != loadGeneration) return;
                if (tile.getParent() != null) tile.setImageBitmap(bitmap);
            });
        });
    }

    private Bitmap decodeThumbnail(Uri uri) {
        ContentResolver resolver = host.getContentResolver();
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Bitmap bitmap = resolver.loadThumbnail(uri, new Size(THUMB_PX, THUMB_PX), null);
                if (bitmap != null) return bitmap;
            } catch (Exception ignored) {
            }
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) return null;
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= THUMB_PX) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) return null;
                return BitmapFactory.decodeStream(in, null, options);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private View buildNoticeBar(int iconRes, String title, String subtitle,
                                String primaryLabel, Runnable primaryAction,
                                String secondaryLabel, Runnable secondaryAction) {
        LinearLayout bar = new LinearLayout(host);
        bar.setOrientation(HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(Ui.rippleRound(host, COLOR_CARD, ACTION_RADIUS_DP));
        bar.setPadding(Ui.dp(host, 14f), 0, Ui.dp(host, 10f), 0);
        bar.setClickable(true);
        bar.setOnClickListener(v -> primaryAction.run());

        ImageView icon = new ImageView(host);
        icon.setImageResource(iconRes);
        icon.setColorFilter(Color.BLACK);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                Ui.dp(host, ICON_DP), Ui.dp(host, ICON_DP));
        iconLp.rightMargin = Ui.dp(host, 10f);
        bar.addView(icon, iconLp);

        LinearLayout texts = new LinearLayout(host);
        texts.setOrientation(VERTICAL);
        texts.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleView = Ui.text(host, title, 14f, Color.BLACK, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        TextView subtitleView = Ui.text(host, subtitle, 11f, Ui.TEXT_SECONDARY, false);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(titleView);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Ui.dp(host, 2f);
        texts.addView(subtitleView, subLp);
        LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textsLp.rightMargin = Ui.dp(host, 8f);
        bar.addView(texts, textsLp);

        TextView primary = buildPill(primaryLabel, true);
        primary.setOnClickListener(v -> primaryAction.run());
        bar.addView(primary, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(host, 32f)));

        if (secondaryLabel != null && secondaryAction != null) {
            TextView secondary = buildPill(secondaryLabel, false);
            secondary.setOnClickListener(v -> secondaryAction.run());
            LinearLayout.LayoutParams secondaryLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(host, 32f));
            secondaryLp.leftMargin = Ui.dp(host, 6f);
            bar.addView(secondary, secondaryLp);
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        int side = Ui.dp(host, SIDE_DP);
        lp.leftMargin = side;
        lp.rightMargin = side;
        bar.setLayoutParams(lp);
        return bar;
    }

    private TextView buildPill(String label, boolean filled) {
        TextView pill = Ui.text(host, label, 13f, filled ? Color.WHITE : Ui.ACCENT, true);
        pill.setGravity(Gravity.CENTER);
        pill.setSingleLine(true);
        pill.setIncludeFontPadding(false);
        pill.setLineSpacing(0f, 1f);
        pill.setPadding(Ui.dp(host, 11f), 0, Ui.dp(host, 11f), 0);
        pill.setMinWidth(Ui.dp(host, 56f));
        pill.setBackground(filled
                ? Ui.rippleRound(host, Ui.ACCENT, 16f)
                : Ui.rippleRoundStroke(host, Color.WHITE, 16f, Ui.ACCENT, 1f));
        pill.setClickable(true);
        pill.setFocusable(true);
        return pill;
    }

    // ---------------------------------------------------------------------
    // 第二排动作：拍照 / 相册 / 文件
    // ---------------------------------------------------------------------

    private void addAction(LinearLayout parent, int iconRes, String label, int index, Runnable action) {
        LinearLayout card = new LinearLayout(host);
        card.setOrientation(VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(Ui.rippleRound(host, COLOR_CARD, ACTION_RADIUS_DP));
        card.setClickable(true);
        card.setFocusable(true);
        card.setContentDescription(label);

        ImageView icon = new ImageView(host);
        icon.setImageResource(iconRes);
        icon.setColorFilter(Color.BLACK);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        card.addView(icon, new LinearLayout.LayoutParams(
                Ui.dp(host, ICON_DP), Ui.dp(host, ICON_DP)));

        TextView text = Ui.text(host, label, LABEL_SP, Color.BLACK, false);
        text.setGravity(Gravity.CENTER);
        text.setSingleLine(true);
        text.setIncludeFontPadding(false);
        text.setLineSpacing(0f, 1f);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        textLp.topMargin = Ui.dp(host, 5f);
        card.addView(text, textLp);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        if (index > 0) lp.leftMargin = Ui.dp(host, ACTION_GAP_DP);
        card.setOnClickListener(v -> {
            if (!disposed) action.run();
        });
        parent.addView(card, lp);
    }

    private void takePhoto() {
        if (disposed) return;
        cleanupCameraPending();
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);

        // 1) 优先：私有缓存 + 自带 PhotoProvider（FileProvider 风格，无需任何存储权限）。
        if (PhotoProvider.isAvailable(host)) {
            File file = null;
            Uri uri = null;
            try {
                file = PhotoProvider.newFile(host, "jpg");
                uri = PhotoProvider.uriFor(host, file);
            } catch (Exception e) {
                file = null;
                uri = null;
            }
            if (uri != null) {
                cameraFile = file;
                cameraUri = uri;
                cameraMode = CAM_PROVIDER;
                prepareCameraIntent(intent, uri);
                if (!tryStart(intent, REQ_CAMERA)) {
                    cleanupCameraPending();
                    toast("没有可用的相机应用");
                }
                return;
            }
        }

        // 2) 未注册 PhotoProvider 时：API 29+ 用 MediaStore IS_PENDING 写入应用自有图片。
        if (Build.VERSION.SDK_INT >= 29) {
            Uri uri = createPendingImage();
            if (uri != null) {
                cameraUri = uri;
                cameraMode = CAM_MEDIASTORE;
                prepareCameraIntent(intent, uri);
                if (!tryStart(intent, REQ_CAMERA)) {
                    cleanupCameraPending();
                    toast("没有可用的相机应用");
                }
                return;
            }
        }

        // 3) 最后兜底（仅 API 26-28 且未注册 PhotoProvider）：不传 EXTRA_OUTPUT，接收缩略图并存到私有缓存。
        cameraMode = CAM_THUMB;
        if (!tryStart(intent, REQ_CAMERA)) {
            cleanupCameraPending();
            toast("没有可用的相机应用");
        }
    }

    private void prepareCameraIntent(Intent intent, Uri uri) {
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("photo", uri));
        try {
            ResolveInfo info = host.getPackageManager().resolveActivity(intent,
                    PackageManager.MATCH_DEFAULT_ONLY);
            if (info != null && info.activityInfo != null && info.activityInfo.packageName != null) {
                String pkg = info.activityInfo.packageName;
                if (!pkg.equals(host.getPackageName())) {
                    host.grantUriPermission(pkg, uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private Uri createPendingImage() {
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME,
                    "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= 29) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/QingChat");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
            }
            return host.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        } catch (Exception e) {
            return null;
        }
    }

    private void cleanupCameraPending() {
        Uri uri = cameraUri;
        File file = cameraFile;
        int mode = cameraMode;
        cameraUri = null;
        cameraFile = null;
        cameraMode = CAM_NONE;
        if (uri != null) {
            try {
                host.revokeUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
            }
        }
        if (mode == CAM_PROVIDER && file != null) {
            try {
                if (file.exists()) file.delete();
            } catch (Exception ignored) {
            }
        } else if (mode == CAM_MEDIASTORE && uri != null) {
            try {
                host.getContentResolver().delete(uri, null, null);
            } catch (Exception ignored) {
            }
        }
    }

    private void handleCameraResult(int resultCode, Intent data) {
        Uri uri = cameraUri;
        File file = cameraFile;
        int mode = cameraMode;
        cameraUri = null;
        cameraFile = null;
        cameraMode = CAM_NONE;

        if (uri != null) {
            try {
                host.revokeUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
            }
        }

        boolean ok = resultCode == Activity.RESULT_OK;
        if (mode == CAM_PROVIDER) {
            if (ok && file != null && file.exists() && file.length() > 0) {
                deliverImage(uri);
            } else {
                if (file != null) {
                    try {
                        file.delete();
                    } catch (Exception ignored) {
                    }
                }
                if (ok) toast("拍照失败，请重试");
            }
            return;
        }

        if (mode == CAM_MEDIASTORE) {
            if (ok && uri != null) {
                long size = mediaSize(uri);
                if (size != 0) {
                    try {
                        ContentValues values = new ContentValues();
                        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        host.getContentResolver().update(uri, values, null, null);
                    } catch (Exception ignored) {
                    }
                    deliverImage(uri);
                } else {
                    try {
                        host.getContentResolver().delete(uri, null, null);
                    } catch (Exception ignored) {
                    }
                    toast("拍照失败，请重试");
                }
            } else if (uri != null) {
                try {
                    host.getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {
                }
            }
            return;
        }

        if (mode == CAM_THUMB && ok) {
            Bitmap bitmap = cameraThumbnail(data);
            if (bitmap != null) {
                File out = saveCaptureBitmap(bitmap);
                if (out != null) {
                    deliverImage(Uri.fromFile(out));
                    return;
                }
            }
            toast("拍照失败，请重试");
        }
    }

    @SuppressWarnings("deprecation")
    private static Bitmap cameraThumbnail(Intent data) {
        if (data == null || data.getExtras() == null) return null;
        Object extra = data.getExtras().get("data");
        return extra instanceof Bitmap ? (Bitmap) extra : null;
    }

    private long mediaSize(Uri uri) {
        try (ParcelFileDescriptor pfd = host.getContentResolver().openFileDescriptor(uri, "r")) {
            return pfd != null ? pfd.getStatSize() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private File saveCaptureBitmap(Bitmap bitmap) {
        try {
            File dir = new File(host.getCacheDir(), "attach");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File out = new File(dir, "capture_" + System.currentTimeMillis() + "_"
                    + UUID.randomUUID().toString().substring(0, 8) + ".jpg");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos)) return null;
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private void openAlbumPicker() {
        if (disposed) return;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                Intent picker = new Intent(MediaStore.ACTION_PICK_IMAGES);
                picker.setType("image/*");
                if (tryStart(picker, REQ_ALBUM)) return;
            } catch (Exception ignored) {
            }
        }
        Intent document = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        document.addCategory(Intent.CATEGORY_OPENABLE);
        document.setType("image/*");
        document.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*"});
        if (!tryStart(document, REQ_ALBUM)) toast("没有可用的相册选择器");
    }

    private void openFilePicker() {
        if (disposed) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[]{"text/*", "image/*", "application/json", "application/xml"});
        if (!tryStart(intent, REQ_FILE)) toast("没有可用的文件选择器");
    }

    private boolean tryStart(Intent intent, int requestCode) {
        try {
            host.startActivityForResult(intent, requestCode);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------------
    // 结果分发与按类型路由
    // ---------------------------------------------------------------------

    private void handleDocumentResult(int requestCode, int resultCode, Intent data) {
        if (disposed || resultCode != Activity.RESULT_OK || data == null) return;
        List<Uri> uris = collectUris(data);
        if (uris.isEmpty()) return;
        if (requestCode == REQ_FILE) {
            Uri uri = uris.get(0);
            routeUri(uri);
            return;
        }
        for (Uri uri : uris) {
            if (disposed) return;
            routeUri(uri);
        }
    }

    private static List<Uri> collectUris(Intent data) {
        List<Uri> out = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount() && out.size() < MAX_PICKED; i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null && !out.contains(uri)) out.add(uri);
            }
        }
        Uri single = data.getData();
        if (single != null && !out.contains(single)) out.add(0, single);
        return out;
    }


    private boolean routeUri(Uri uri) {
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) return false;
        String mime = resolveMime(uri);
        if (isImageMime(mime)) {
            deliverImage(uri);
            return true;
        }
        if (isTextMime(mime)) {
            deliverText(uri);
            return true;
        }
        if (isClearlyBinaryMime(mime)) {
            toast("仅支持文本和图片文件");
            return false;
        }
        byte[] head = readHead(uri, 1024);
        if (head != null && head.length > 0) {
            if (looksLikeImage(head, head.length)) {
                deliverImage(uri);
                return true;
            }
            if (looksLikeText(head, head.length)) {
                deliverText(uri);
                return true;
            }
        }
        toast("仅支持文本和图片文件");
        return false;
    }

    private String resolveMime(Uri uri) {
        String mime = null;
        try {
            mime = host.getContentResolver().getType(uri);
        } catch (Exception ignored) {
        }
        if (mime != null) {
            int semi = mime.indexOf(';');
            if (semi >= 0) mime = mime.substring(0, semi);
            mime = mime.trim().toLowerCase(Locale.US);
        }
        if (mime == null || mime.isEmpty() || "application/octet-stream".equals(mime)) {
            String byName = mimeFromName(displayName(uri));
            if (byName != null) mime = byName;
        }
        return mime;
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor cursor = host.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) name = cursor.getString(index);
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.isEmpty()) {
            try {
                name = uri.getLastPathSegment();
            } catch (Exception ignored) {
            }
        }
        return name;
    }

    private static String mimeFromName(String name) {
        if (name == null) return null;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return null;
        String ext = name.substring(dot + 1).toLowerCase(Locale.US);
        switch (ext) {
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "gif":
                return "image/gif";
            case "webp":
                return "image/webp";
            case "bmp":
                return "image/bmp";
            case "heic":
                return "image/heic";
            case "heif":
                return "image/heif";
            case "avif":
                return "image/avif";
            case "txt":
            case "text":
            case "log":
            case "ini":
            case "conf":
            case "cfg":
            case "properties":
            case "toml":
                return "text/plain";
            case "md":
            case "markdown":
                return "text/markdown";
            case "csv":
                return "text/csv";
            case "tsv":
                return "text/tab-separated-values";
            case "json":
                return "application/json";
            case "xml":
                return "application/xml";
            case "yaml":
            case "yml":
                return "application/yaml";
            case "html":
            case "htm":
                return "text/html";
            case "css":
                return "text/css";
            case "js":
            case "mjs":
                return "text/javascript";
            default:
                return null;
        }
    }

    private static boolean isImageMime(String mime) {
        return mime != null && mime.startsWith("image/");
    }

    private static boolean isClearlyBinaryMime(String mime) {
        if (mime == null || mime.isEmpty() || "application/octet-stream".equals(mime)) return false;
        if (mime.startsWith("video/") || mime.startsWith("audio/") || mime.startsWith("font/")) {
            return true;
        }
        return "application/pdf".equals(mime)
                || "application/zip".equals(mime)
                || "application/x-zip-compressed".equals(mime)
                || "application/gzip".equals(mime)
                || "application/java-archive".equals(mime)
                || "application/msword".equals(mime)
                || mime.startsWith("application/vnd.openxmlformats-officedocument.");
    }

    private static boolean isTextMime(String mime) {
        if (mime == null) return false;
        if (mime.startsWith("text/")) return true;
        if (mime.endsWith("+json") || mime.endsWith("+xml")) return true;
        switch (mime) {
            case "application/json":
            case "application/xml":
            case "application/javascript":
            case "application/x-javascript":
            case "application/ecmascript":
            case "application/yaml":
            case "application/x-yaml":
            case "application/toml":
            case "application/sql":
            case "application/rtf":
            case "application/x-sh":
            case "application/csv":
                return true;
            default:
                return false;
        }
    }

    private byte[] readHead(Uri uri, int max) {
        try (InputStream in = host.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            byte[] buffer = new byte[max];
            int total = 0;
            while (total < max) {
                int read = in.read(buffer, total, max - total);
                if (read < 0) break;
                total += read;
            }
            if (total == max) return buffer;
            byte[] out = new byte[total];
            System.arraycopy(buffer, 0, out, 0, total);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean looksLikeImage(byte[] b, int n) {
        if (n >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return true;
        }
        if (n >= 4 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return true;
        }
        if (n >= 4 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return true;
        if (n >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return true;
        }
        if (n >= 14 && b[0] == 'B' && b[1] == 'M'
                && b[6] == 0 && b[7] == 0 && b[8] == 0 && b[9] == 0) {
            return true;
        }
        return n >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
    }

    private static boolean looksLikeText(byte[] b, int n) {
        if (n <= 0) return true;
        if (n >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) {
            return true;
        }
        if (n >= 2 && (((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE)
                || ((b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF))) {
            return true;
        }
        int suspicious = 0;
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xFF;
            if (c == 0) return false;
            if (c < 0x20 && c != '\n' && c != '\r' && c != '\t' && c != '\f' && c != '\b') {
                suspicious++;
            }
        }
        return suspicious * 20 <= n;
    }

    // ---------------------------------------------------------------------
    // 权限
    // ---------------------------------------------------------------------

    private boolean hasMediaPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (isGranted(PERM_READ_MEDIA_IMAGES)) return true;
            return Build.VERSION.SDK_INT >= 34 && isGranted(PERM_READ_MEDIA_VISUAL_USER_SELECTED);
        }
        return isGranted(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private boolean isPartialOnly() {
        return Build.VERSION.SDK_INT >= 34
                && !isGranted(PERM_READ_MEDIA_IMAGES)
                && isGranted(PERM_READ_MEDIA_VISUAL_USER_SELECTED);
    }

    private boolean isGranted(String permission) {
        try {
            return host.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    private String primaryMediaPermission() {
        return Build.VERSION.SDK_INT >= 33
                ? PERM_READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private void requestMediaPermission() {
        if (disposed) return;
        if (hasMediaPermission()) {
            queryDenied = false;
            refreshRecent();
            return;
        }
        String primary = primaryMediaPermission();
        if (!isPermissionDeclared(primary)) {
            toast("应用未声明照片权限，请使用系统选择器");
            return;
        }
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(PERM_READ_MEDIA_IMAGES);
            if (Build.VERSION.SDK_INT >= 34 && isPermissionDeclared(PERM_READ_MEDIA_VISUAL_USER_SELECTED)) {
                perms.add(PERM_READ_MEDIA_VISUAL_USER_SELECTED);
            }
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        try {
            host.requestPermissions(perms.toArray(new String[0]), REQ_PERMISSION);
        } catch (Exception e) {
            toast("无法请求照片权限");
        }
    }

    @SuppressWarnings("deprecation")
    private boolean isPermissionDeclared(String permission) {
        try {
            PackageInfo info;
            if (Build.VERSION.SDK_INT >= 33) {
                info = host.getPackageManager().getPackageInfo(host.getPackageName(),
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS));
            } else {
                info = host.getPackageManager().getPackageInfo(host.getPackageName(),
                        PackageManager.GET_PERMISSIONS);
            }
            String[] requested = info.requestedPermissions;
            if (requested != null) {
                for (String item : requested) {
                    if (permission.equals(item)) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void openAppSettings() {
        if (disposed) return;
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", host.getPackageName(), null));
            host.startActivity(intent);
        } catch (Exception e) {
            toast("无法打开系统设置");
        }
    }

    // ---------------------------------------------------------------------
    // 回调与工具
    // ---------------------------------------------------------------------

    private void deliverImage(Uri uri) {
        if (disposed || uri == null) return;
        close();
        if (listener != null) listener.image(uri);
    }

    private void deliverText(Uri uri) {
        if (disposed || uri == null) return;
        close();
        if (listener != null) listener.text(uri);
    }

    private void toast(String message) {
        try {
            if (!host.isDestroyed()) {
                Toast.makeText(host, message, Toast.LENGTH_SHORT).show();
            }
        } catch (Exception ignored) {
        }
    }
}
