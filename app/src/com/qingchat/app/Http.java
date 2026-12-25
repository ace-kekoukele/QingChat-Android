package com.qingchat.app;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** 轻量 HTTP 工具：只用 HTTPS、不跟随重定向、限制错误体大小、保留状态码/错误码/request ID。 */
final class Http {

    static final int CONNECT_TIMEOUT_MS = 10_000;
    static final int JSON_READ_TIMEOUT_MS = 20_000;
    static final int STREAM_READ_TIMEOUT_MS = 120_000;
    static final int MAX_JSON_BYTES = 2 * 1024 * 1024;
    static final int MAX_ERROR_BYTES = 64 * 1024;

    static final String USER_AGENT = "GPT/1.1 (Android; local self-use)";

    private Http() {
    }

    static HttpURLConnection openGet(String url, String bearer, int readTimeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(readTimeoutMs);
        conn.setUseCaches(false);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        if (bearer != null && !bearer.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearer);
        }
        return conn;
    }

    static HttpURLConnection openPost(String url, String bearer, String contentType, String accept,
                                      int readTimeoutMs, boolean output) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(readTimeoutMs);
        conn.setUseCaches(false);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Accept", accept);
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Content-Type", contentType);
        if (bearer != null && !bearer.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearer);
        }
        conn.setDoOutput(output);
        return conn;
    }

    static JSONObject getJson(String url, String bearer, int readTimeoutMs) throws ApiException {
        return getJson(url, bearer, readTimeoutMs, null);
    }

    static JSONObject getJson(String url, String bearer, int readTimeoutMs,
                              java.util.function.Consumer<java.net.HttpURLConnection> inspect) throws ApiException {
        HttpURLConnection conn = null;
        try {
            conn = openGet(url, bearer, readTimeoutMs);
            int status = conn.getResponseCode();
            if (inspect != null) inspect.accept(conn);
            String requestId = requestIdOf(conn);
            if (status < 200 || status >= 300) {
                throw errorFromResponse(status, conn.getErrorStream(), requestId, true);
            }
            String body = readLimited(conn.getInputStream(), MAX_JSON_BYTES);
            try {
                return new JSONObject(body);
            } catch (JSONException e) {
                throw ApiException.protocol("服务器返回了无法解析的 JSON", true);
            }
        } catch (SocketTimeoutException e) {
            throw new ApiException("请求超时，请稍后重试", 0, "timeout", "", "", true, true,
                    ApiException.Recovery.RETRY_LATER);
        } catch (IOException e) {
            throw ApiException.network("网络连接失败，请检查网络后重试");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static JSONObject postFormJson(String url, Map<String, String> form, int readTimeoutMs) throws ApiException {
        HttpURLConnection conn = null;
        try {
            conn = openPost(url, null, "application/x-www-form-urlencoded; charset=utf-8", "application/json",
                    readTimeoutMs, true);
            byte[] body = formEncode(form).getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int status = conn.getResponseCode();
            String requestId = requestIdOf(conn);
            if (status < 200 || status >= 300) {
                throw errorFromResponse(status, conn.getErrorStream(), requestId, true);
            }
            String response = readLimited(conn.getInputStream(), MAX_JSON_BYTES);
            try {
                return new JSONObject(response);
            } catch (JSONException e) {
                throw ApiException.protocol("令牌端点返回了无法解析的 JSON", true);
            }
        } catch (SocketTimeoutException e) {
            throw new ApiException("请求超时，请稍后重试", 0, "timeout", "", "", true, true,
                    ApiException.Recovery.RETRY_LATER);
        } catch (IOException e) {
            throw ApiException.network("网络连接失败，请检查网络后重试");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 撤销端点成功时返回空 HTTP 200。 */
    static void postFormExpectEmpty200(String url, Map<String, String> form, int readTimeoutMs)
            throws ApiException {
        HttpURLConnection conn = null;
        try {
            conn = openPost(url, null, "application/x-www-form-urlencoded; charset=utf-8", "application/json",
                    readTimeoutMs, true);
            byte[] body = formEncode(form).getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int status = conn.getResponseCode();
            String requestId = requestIdOf(conn);
            if (status != 200) {
                throw errorFromResponse(status, conn.getErrorStream(), requestId, true);
            }
            // 成功响应体为空；若有内容也只需丢弃。
            InputStream in = conn.getInputStream();
            if (in != null) {
                try {
                    drainLimited(in, MAX_ERROR_BYTES);
                } finally {
                    in.close();
                }
            }
        } catch (SocketTimeoutException e) {
            throw new ApiException("请求超时，请稍后重试", 0, "timeout", "", "", true, true,
                    ApiException.Recovery.RETRY_LATER);
        } catch (IOException e) {
            throw ApiException.network("网络连接失败，请检查网络后重试");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static String formEncode(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (!first) sb.append('&');
            first = false;
            sb.append(OAuthPkce.encode(e.getKey())).append('=').append(OAuthPkce.encode(e.getValue()));
        }
        return sb.toString();
    }

    static ApiException errorFromResponse(int status, InputStream errorStream, String requestId,
                                          boolean beforeStream) {
        String raw = "";
        if (errorStream != null) {
            try {
                raw = readLimited(errorStream, MAX_ERROR_BYTES);
            } catch (IOException ignored) {
                raw = "";
            } finally {
                try {
                    errorStream.close();
                } catch (IOException ignored) {
                }
            }
        }
        String code = "";
        String message = "";
        String param = "";
        String bodyRequestId = "";
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                JSONObject obj = new JSONObject(raw);
                bodyRequestId = obj.optString("request_id", "");
                JSONObject err = obj.optJSONObject("error");
                if (err != null) {
                    code = err.optString("code", "");
                    if (code.isEmpty()) code = err.optString("type", "");
                    message = err.optString("message", "");
                    param = err.optString("param", "");
                } else if (obj.has("error") && obj.opt("error") instanceof String) {
                    // OAuth 令牌/撤销端点错误：{"error":"invalid_grant","error_description":"..."}
                    code = obj.optString("error", "");
                    message = obj.optString("error_description", "");
                    if (message.isEmpty()) message = code;
                } else if (obj.has("detail")) {
                    Object detail = obj.opt("detail");
                    message = detail instanceof String ? (String) detail : String.valueOf(detail);
                } else if (obj.has("message")) {
                    message = obj.optString("message", "");
                }
            } catch (JSONException e) {
                message = raw.trim();
            }
        }
        if (requestId == null || requestId.isEmpty()) requestId = bodyRequestId;
        if (message.length() > 600) message = message.substring(0, 600) + "…";
        if (code.isEmpty()) {
            code = beforeStream && status >= 400 ? "http_" + status : "request_failed";
        }
        if (message.trim().isEmpty()) {
            message = "请求失败（HTTP " + status + "）";
        }
        ApiException.Recovery recovery = ApiException.recoveryFor(code, status, beforeStream);
        return new ApiException(message, status, code, param, requestId == null ? "" : requestId,
                beforeStream, false, recovery);
    }

    static String requestIdOf(HttpURLConnection conn) {
        String id = conn.getHeaderField("x-request-id");
        if (id == null || id.isEmpty()) id = conn.getHeaderField("openai-request-id");
        if (id == null || id.isEmpty()) id = conn.getHeaderField("request-id");
        return id == null ? "" : id;
    }

    static String readLimited(InputStream in, int maxBytes) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            int allow = Math.min(n, maxBytes - total);
            if (allow > 0) out.write(buf, 0, allow);
            total += n;
            if (total >= maxBytes) break;
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static void drainLimited(InputStream in, int maxBytes) throws IOException {
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total >= maxBytes) break;
        }
    }
}
