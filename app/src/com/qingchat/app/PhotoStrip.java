package com.qingchat.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

/** A local queue for the current chat. Only the send action transfers the file names into history. */
final class PhotoStrip extends HorizontalScrollView {
    private final Activity host;
    private final ExecutorService io;
    private final Runnable changed;
    private final LinearLayout line;
    private final SharedPreferences store;
    private final List<String> files = new ArrayList<>();
    private String bound = "";
    private int importing;

    PhotoStrip(Activity host, ExecutorService io, Runnable changed) {
        super(host);
        this.host = host;
        this.io = io;
        this.changed = changed;
        store = host.getSharedPreferences("photo_drafts", Context.MODE_PRIVATE);
        line = Ui.row(host);
        addView(line);
        setHorizontalScrollBarEnabled(false);
        setVisibility(GONE);
    }

    private int dp(float size) { return Ui.dp(host, size); }
    boolean hasPhotos() { return !files.isEmpty(); }
    boolean busy() { return importing != 0; }
    private String key(String account, Models.Conversation chat) {
        return account.isEmpty() ? "" : account + ":" + (chat == null ? "new" : chat.id);
    }
    void bind(String account, Models.Conversation chat) {
        String key = key(account, chat);
        if (bound.equals(key)) return;
        bound = key;
        files.clear();
        if (!bound.isEmpty()) {
            for (String f : store.getString(key, "").split(",")) if (PhotoParts.isValidPhotoName(f)) files.add(f);
        }
        drawPreviews();
    }
    void accept(Uri uri) {
        if (bound.isEmpty() || uri == null) return;
        if (files.size() + importing >= 4) {
            Toast.makeText(host, "每条消息最多添加 4 张图片", Toast.LENGTH_SHORT).show();
            return;
        }
        final String target = bound;
        importing++;
        changed.run();
        io.execute(() -> {
            try {
                String ref = PhotoParts.importPhoto(host, uri);
                host.runOnUiThread(() -> {
                    importing--;
                    if (host.isDestroyed() || !target.equals(bound)) {
                        PhotoParts.delete(host, ref);
                        if (!host.isDestroyed()) changed.run();
                        return;
                    }
                    files.add(ref);
                    writeDraft();
                });
            } catch (Exception bad) {
                host.runOnUiThread(() -> {
                    importing--;
                    if (host.isDestroyed()) return;
                    changed.run();
                    Toast.makeText(host, "无法读取图片，请选择 24 MB 以内的有效图片", Toast.LENGTH_SHORT).show();
                });
            }
        });
    }
    void attachTo(Models.Message user) {
        user.photos.addAll(files);
        files.clear();
        writeDraft();
    }
    void forget(String account, Models.Conversation chat) {
        String key = key(account, chat);
        List<String> obsolete = new ArrayList<>();
        for (String f : store.getString(key, "").split(",")) if (PhotoParts.isValidPhotoName(f)) obsolete.add(f);
        for (Models.Message m : chat.messages) obsolete.addAll(m.photos);
        store.edit().remove(key).apply();
        if (bound.equals(key)) { files.clear(); drawPreviews(); }
        io.execute(() -> { for (String f : obsolete) PhotoParts.delete(host, f); });
    }
    private void writeDraft() {
        if (files.isEmpty()) store.edit().remove(bound).apply();
        else store.edit().putString(bound, android.text.TextUtils.join(",", files)).apply();
        drawPreviews();
        changed.run();
    }
    private void drawPreviews() {
        line.removeAllViews();
        setVisibility(hasPhotos() ? VISIBLE : GONE);
        for (String ref : files) {
            FrameLayout tile = new FrameLayout(host);
            tile.addView(thumbnail(ref), new FrameLayout.LayoutParams(dp(60),dp(60),Gravity.CENTER));
            ImageButton remove = Ui.iconButton(host,R.drawable.ic_close,Ui.WHITE,"移除图片",26);
            remove.setBackground(Ui.rippleCircle(host,0xb3000000));
            remove.setOnClickListener(v -> {
                if (files.remove(ref)) {
                    writeDraft();
                    io.execute(() -> PhotoParts.delete(host,ref));
                }
            });
            tile.addView(remove, new FrameLayout.LayoutParams(dp(26),dp(26),Gravity.TOP|Gravity.END));
            line.addView(tile,Ui.lp(dp(74),dp(74)));
        }
    }
    void addHistoryImages(LinearLayout container,List<String> images) {
        if (images.isEmpty()) return;
        LinearLayout row=Ui.row(host);
        row.setGravity(Gravity.END);
        for(String ref:images) {
            int size = images.size() == 1 ? 132 : images.size() == 2 ? 96 : 64;
            LinearLayout.LayoutParams lp=Ui.lp(dp(size),dp(size));
            lp.leftMargin=dp(6);
            row.addView(thumbnail(ref),lp);
        }
        LinearLayout.LayoutParams block=Ui.matchWidth();
        block.bottomMargin=dp(8);
        container.addView(row,block);
    }
    private ImageView thumbnail(String ref) {
        ImageView view=new ImageView(host);
        view.setContentDescription("预览图片");
        view.setBackground(Ui.roundRect(host,Ui.INPUT_BG,12));
        view.setClipToOutline(true);
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        view.setOnClickListener(v -> {
            ImageView big = new ImageView(host);
            big.setAdjustViewBounds(true);
            big.setScaleType(ImageView.ScaleType.FIT_CENTER);
            big.setImageDrawable(view.getDrawable());
            new AlertDialog.Builder(host).setView(big).setPositiveButton("关闭",null).show();
            decode(big,ref,1024);
        });
        decode(view,ref,Math.min(480,dp(138)));
        return view;
    }
    private void decode(ImageView view, String ref, int size) {
        io.execute(() -> {
            try {
                Bitmap bitmap=PhotoParts.preview(host,ref,size);
                view.post(() -> { if(!host.isDestroyed()) view.setImageBitmap(bitmap); });
            } catch(IOException invalid) {
                view.post(() -> view.setContentDescription("图片已不可用"));
            }
        });
    }
}
