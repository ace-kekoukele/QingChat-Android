package com.qingchat.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 仅绑定 127.0.0.1 的一次性回调监听器。固定路径 /auth/callback，只接受 GET，校验 Host 头，
 * 不把回调参数写入响应页面，避免令牌/授权码泄漏到浏览器内容。
 */
final class LoopbackServer {

    private static final int MAX_REQUEST_LINE = 8192;
    private static final int MAX_HEADER_BYTES = 16384;

    private final ServerSocket server;
    private final int port;
    private volatile boolean closed = false;

    LoopbackServer() throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 5);
        this.server = s;
        this.port = s.getLocalPort();
    }

    int getPort() {
        return port;
    }

    String getRedirectUri() {
        return OAuthPkce.redirectUriForPort(port);
    }

    void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
        }
    }

    /** 阻塞等待回调，返回原始 query 字符串；超时、取消或关闭时抛出 AuthException。 */
    String awaitCallback(long timeoutMs) throws AuthException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            while (true) {
                if (closed) throw new AuthException("已取消登录", "canceled");
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) throw new AuthException("登录超时，请重新开始", "timeout");
                Socket socket = null;
                try {
                    server.setSoTimeout((int) Math.max(1, Math.min(1000, remaining)));
                    socket = server.accept();
                } catch (SocketTimeoutException e) {
                    continue;
                } catch (SocketException e) {
                    if (closed) throw new AuthException("已取消登录", "canceled");
                    throw new AuthException("本地回调监听失败，请重试", "loopback_failed");
                }
                String query = handleConnection(socket);
                if (query != null) return query;
            }
        } catch (IOException e) {
            if (closed) throw new AuthException("已取消登录", "canceled");
            throw new AuthException("本地回调监听失败，请重试", "loopback_failed");
        } finally {
            close();
        }
    }

    /** 返回 null 表示该连接不是有效回调（例如 favicon），继续等待。 */
    private String handleConnection(Socket socket) throws IOException {
        try {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String requestLine = readLine(in, MAX_REQUEST_LINE);
            if (requestLine == null || requestLine.isEmpty()) {
                send(out, 400, page("请求无效", "请返回 GPT 应用重新登录。"));
                return null;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 3) {
                send(out, 400, page("请求无效", "请返回 GPT 应用重新登录。"));
                return null;
            }
            String method = parts[0];
            String target = parts[1];
            String host = "";
            int headerBytes = 0;
            while (true) {
                String line = readLine(in, MAX_HEADER_BYTES);
                if (line == null || line.isEmpty()) break;
                headerBytes += line.length() + 2;
                if (headerBytes > MAX_HEADER_BYTES) {
                    send(out, 431, page("请求过大", "请返回 GPT 应用重新登录。"));
                    return null;
                }
                if (line.toLowerCase(Locale.ROOT).startsWith("host:")) {
                    host = line.substring(5).trim();
                }
            }
            String expectedHost = OAuthPkce.REDIRECT_HOST + ":" + port;
            if (!expectedHost.equals(host)) {
                send(out, 400, page("请求来源无效", "请通过 127.0.0.1 回调地址完成登录。"));
                return null;
            }
            String path;
            String rawQuery;
            try {
                if (target.startsWith("http://") || target.startsWith("https://")) {
                    URI uri = new URI(target);
                    path = uri.getRawPath();
                    rawQuery = uri.getRawQuery();
                } else {
                    int q = target.indexOf('?');
                    path = q < 0 ? target : target.substring(0, q);
                    rawQuery = q < 0 ? null : target.substring(q + 1);
                }
            } catch (Exception e) {
                send(out, 400, page("请求无效", "请返回 GPT 应用重新登录。"));
                return null;
            }
            if (!"GET".equals(method) || !OAuthPkce.REDIRECT_PATH.equals(path)) {
                send(out, 404, page("未找到", "此地址不是登录回调地址。"));
                return null;
            }
            send(out, 200, page("授权流程已返回", "请回到 GPT 应用查看登录结果，然后关闭此页面。"));
            return rawQuery == null ? "" : rawQuery;
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String readLine(InputStream in, int maxBytes) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        int count = 0;
        while ((b = in.read()) != -1) {
            count++;
            if (count > maxBytes) throw new IOException("request line too long");
            if (b == '\n') break;
            if (b != '\r') sb.append((char) (b & 0xff));
        }
        if (b == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private static void send(OutputStream out, int status, String html) throws IOException {
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        String reason;
        switch (status) {
            case 200: reason = "OK"; break;
            case 404: reason = "Not Found"; break;
            case 431: reason = "Request Header Fields Too Large"; break;
            default: reason = "Bad Request"; break;
        }
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Referrer-Policy: no-referrer\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String page(String title, String message) {
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + title + "</title><style>"
                + "body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;"
                + "background:#f6f7fb;color:#1f2328;font-family:system-ui,-apple-system,'Segoe UI',sans-serif}"
                + ".card{max-width:420px;margin:24px;padding:28px 24px;border-radius:20px;background:#fff;"
                + "box-shadow:0 10px 30px rgba(20,30,60,.08);text-align:center}"
                + ".mark{width:48px;height:48px;line-height:48px;margin:0 auto 14px;border-radius:14px;"
                + "background:#4d6bfe;color:#fff;font-weight:700;font-size:24px}"
                + "h1{font-size:20px;margin:0 0 10px}p{font-size:14px;line-height:1.7;color:#5b6472;margin:0}"
                + "</style></head><body><div class=\"card\"><div class=\"mark\">Q</div>"
                + "<h1>" + title + "</h1><p>" + message + "</p></div></body></html>";
    }
}
