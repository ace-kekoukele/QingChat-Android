package com.qingchat.app;

import java.net.HttpURLConnection;
import java.util.concurrent.atomic.AtomicBoolean;

/** 停止生成：置位取消标记并断开正在读取的 HTTP 连接，让阻塞中的 read 立即返回。 */
final class CancelToken {
    private final AtomicBoolean canceled = new AtomicBoolean(false);
    private volatile HttpURLConnection connection;

    void attach(HttpURLConnection conn) {
        this.connection = conn;
        if (canceled.get() && conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    void cancel() {
        canceled.set(true);
        HttpURLConnection conn = this.connection;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    boolean isCanceled() {
        return canceled.get();
    }
}
