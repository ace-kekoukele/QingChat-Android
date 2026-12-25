package com.qingchat.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 会员额度推理接口：只访问 /v1/models 与 /v1/responses。
 * 每次 Responses 请求固定 store=false、stream=true，input 携带完整历史，不发送 preview-limitations 禁止的字段。
 */
final class ApiClient {

    interface DeltaListener {
        void onDelta(String delta);
    }

    interface PhotoReader { String read(String fileName) throws IOException; }
    interface UsageListener { void accept(String accountKey, WeeklyQuota quota, String plan, String credits); }
    private final Endpoints endpoints;
    private final PhotoReader reader;
    private final UsageListener usage;

    ApiClient(Endpoints endpoints, PhotoReader reader, UsageListener usage) {
        this.endpoints = endpoints == null ? Endpoints.PRODUCTION : endpoints;
        this.reader = reader;
        this.usage = usage;
    }

    private void quotaHeaders(String key, HttpURLConnection conn) {
        WeeklyQuota q = WeeklyQuota.fromHeaders(conn::getHeaderField, System.currentTimeMillis());
        String balance = conn.getHeaderField("x-codex-credits-balance");
        if (q != null || balance != null) usage.accept(key, q, null, balance);
    }

    private void quotaEvent(String key, JSONObject obj) {
        if (obj == null) return;
        WeeklyQuota q = WeeklyQuota.fromEvent(obj, System.currentTimeMillis());
        JSONObject credits = obj.optJSONObject("credits");
        String plan = obj.optString("plan_type", "");
        if (q != null || credits != null || !plan.isEmpty())
            usage.accept(key, q, plan, credits == null ? null : credits.optString("balance", ""));
    }

    /** Recheck metadata at the authorized catalog endpoint without generating a reply,
     * requesting a different scope, or sending this OAuth credential to another host. */
    WeeklyQuota checkCurrentWindow(String accessToken, String accountKey) throws ApiException {
        if (accessToken == null || accessToken.isEmpty()) throw ApiException.protocol("当前账号没有有效授权", true);
        final WeeklyQuota[] window = new WeeklyQuota[1];
        JSONObject catalog = Http.getJson(endpoints.modelsEndpoint, accessToken, Http.JSON_READ_TIMEOUT_MS,
                connection -> window[0] = WeeklyQuota.fromHeaders(connection::getHeaderField, System.currentTimeMillis()));
        if (catalog.optJSONArray("models") == null) throw ApiException.protocol("未能核对授权", true);
        WeeklyQuota body = WeeklyQuota.fromEvent(catalog, System.currentTimeMillis());
        WeeklyQuota result = body == null ? window[0] : body;
        if (result != null) usage.accept(accountKey, result, null, null);
        return result;
    }

    List<Models.ModelInfo> listModels(String accessToken, String accountKey) throws ApiException {
        JSONObject obj = Http.getJson(endpoints.modelsEndpoint, accessToken, Http.JSON_READ_TIMEOUT_MS,
                connection -> quotaHeaders(accountKey, connection));
        quotaEvent(accountKey, obj);
        JSONArray models = obj.optJSONArray("models");
        if (models == null) {
            throw ApiException.protocol("模型列表响应缺少 models 数组", true);
        }
        List<Models.ModelInfo> out = new ArrayList<>();
        for (int i = 0; i < models.length(); i++) {
            JSONObject item = models.optJSONObject(i);
            if (item == null) continue;
            if (!"list".equals(item.optString("visibility", ""))) continue;
            String slug = item.optString("slug", "").trim();
            if (slug.isEmpty()) continue;
            String display = item.optString("display_name", "").trim();
            String fallback = item.optString("default_reasoning_effort", "");
            String defaultEffort = item.optString("default_reasoning_level", fallback).trim();
            out.add(new Models.ModelInfo(slug, display, reasoningLevels(item), defaultEffort));
        }
        return out;
    }

    static List<String> reasoningLevels(JSONObject model) {
        JSONArray levels = model.optJSONArray("supported_reasoning_levels");
        if (levels == null) levels = model.optJSONArray("supported_reasoning_efforts");
        List<String> values = new ArrayList<>();
        if (levels == null) return values;
        for (int i = 0; i < levels.length(); i++) {
            Object level = levels.opt(i);
            if (level instanceof JSONObject) level = ((JSONObject) level).opt("effort");
            if (!(level instanceof String)) continue;
            String value = ((String) level).trim();
            if (!value.isEmpty() && !values.contains(value)) values.add(value);
        }
        return values;
    }

    static JSONObject buildResponsesBody(Models.ModelInfo model, String choice, List<Models.Message> history)
            throws JSONException {
        try {
            return buildResponsesBody(model, choice, history, file -> { throw new IOException(); });
        } catch (IOException ex) { throw new JSONException("缺少图片读取器"); }
    }

    static JSONObject buildResponsesBody(Models.ModelInfo model, String choice, List<Models.Message> history,
                                         PhotoReader reader) throws JSONException, IOException {
        int totalImageChars = 0;
        JSONArray input = new JSONArray();
        if (history != null) {
            for (Models.Message m : history) {
                if (m == null) continue;
                String role = m.role;
                if (!Models.ROLE_USER.equals(role) && !Models.ROLE_ASSISTANT.equals(role)) continue;
                boolean pictures = m.isUser() && !m.photos.isEmpty();
                if (!pictures && (m.content == null || m.content.isEmpty())) continue;
                JSONObject item = new JSONObject();
                item.put("role", role);
                if (!pictures) {
                    item.put("content", m.content);
                } else {
                    JSONArray parts = new JSONArray();
                    if (m.content != null && !m.content.isEmpty()) {
                        parts.put(new JSONObject().put("type", "input_text").put("text", m.content));
                    }
                    for (String name : m.photos) {
                        String image = reader.read(name);
                        totalImageChars += image.length();
                        if (totalImageChars > 12 * 1024 * 1024) throw new IOException("too_many_images");
                        parts.put(new JSONObject().put("type", "input_image").put("image_url", image));
                    }
                    item.put("content", parts);
                }
                input.put(item);
            }
        }
        JSONObject body = new JSONObject();
        body.put("model", model.slug);
        String effort = model.resolveEffort(choice);
        if (!effort.isEmpty()) body.put("reasoning", new JSONObject().put("effort", effort));
        body.put("input", input);
        body.put("store", false);
        body.put("stream", true);
        return body;
    }

    Models.StreamResult streamResponse(String accessToken, String accountKey, Models.ModelInfo selected, String effort,
                                       List<Models.Message> history,
                                       DeltaListener listener, CancelToken cancel) throws ApiException {
        String model = selected == null ? null : selected.slug;
        if (model == null || model.trim().isEmpty()) {
            throw new ApiException("请先选择模型", 0, "missing_model", "", "", true, false,
                    ApiException.Recovery.GENERAL);
        }
        JSONObject bodyObj;
        try {
            bodyObj = buildResponsesBody(selected, effort, history, reader);
        } catch (IOException e) {
            throw ApiException.protocol("too_many_images".equals(e.getMessage())
                    ? "这段对话中的图片较多，请新建对话后再试。" : "无法读取图片，请重新选择。", true);
        } catch (JSONException e) {
            throw ApiException.protocol("无法构造请求体", true);
        }
        JSONArray input = bodyObj.optJSONArray("input");
        if (input == null || input.length() == 0) {
            throw new ApiException("没有可发送的消息", 0, "empty_input", "", "", true, false,
                    ApiException.Recovery.GENERAL);
        }
        if (accessToken == null || accessToken.isEmpty()) {
            throw new ApiException("登录状态无效，请重新登录", 401, "missing_access_token", "", "", true, false,
                    ApiException.Recovery.REAUTH);
        }
        byte[] bytes = bodyObj.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = null;
        String requestId = "";
        try {
            conn = Http.openPost(endpoints.responsesEndpoint, accessToken, "application/json; charset=utf-8",
                    "text/event-stream", Http.STREAM_READ_TIMEOUT_MS, true);
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setFixedLengthStreamingMode(bytes.length);
            if (cancel != null) cancel.attach(conn);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
                out.flush();
            }
            int status = conn.getResponseCode();
            requestId = Http.requestIdOf(conn);
            quotaHeaders(accountKey, conn);
            if (cancel != null && cancel.isCanceled()) {
                return StreamResultHolder.canceled();
            }
            if (status < 200 || status >= 300) {
                throw Http.errorFromResponse(status, conn.getErrorStream(), requestId, true);
            }
            InputStream in = conn.getInputStream();
            if (in == null) {
                return Models.StreamResult.failed(ApiException.protocol("响应流为空", false));
            }
            final boolean[] completed = {false};
            final ApiException[] streamError = {null};
            final String rid = requestId;
            try {
                SseParser.parse(new InputStreamReader(in, StandardCharsets.UTF_8), cancel, (event, data) -> {
                    if ("[DONE]".equals(data.trim())) return;
                    JSONObject obj;
                    try {
                        obj = new JSONObject(data);
                    } catch (JSONException e) {
                        throw new StreamFormatException("SSE JSON 无效");
                    }
                    String type = obj.optString("type", "");
                    if (type.isEmpty()) type = event;
                    if (obj.has("rate_limits") || obj.has("rate_limit") || obj.has("rateLimits") || obj.has("credits")) quotaEvent(accountKey, obj);
                    if (obj.has("response")) quotaEvent(accountKey, obj.optJSONObject("response"));
                    switch (type) {
                        case "response.output_text.delta": {
                            String delta = obj.optString("delta", "");
                            if (!delta.isEmpty() && listener != null) listener.onDelta(delta);
                            break;
                        }
                        case "response.completed": {
                            completed[0] = true;
                            throw new StreamAbort();
                        }
                        case "response.failed": {
                            streamError[0] = failedEventError(obj, rid);
                            throw new StreamAbort();
                        }
                        case "response.incomplete": {
                            streamError[0] = incompleteEventError(obj, rid);
                            throw new StreamAbort();
                        }
                        case "error": {
                            String code = obj.optString("code", "stream_error");
                            String message = obj.optString("message", "流式响应返回错误");
                            String param = obj.optString("param", "");
                            int mapped = ApiException.statusForCode(code);
                            streamError[0] = new ApiException(message, mapped, code, param, rid, false, false,
                                    ApiException.recoveryFor(code, mapped, false));
                            throw new StreamAbort();
                        }
                        default:
                            break;
                    }
                });
            } catch (StreamAbort ignored) {
                // 已收到终止事件（completed / failed / incomplete / error），停止读取。
            } catch (StreamFormatException e) {
                if (cancel != null && cancel.isCanceled()) return StreamResultHolder.canceled();
                return Models.StreamResult.failed(new ApiException("流式响应格式无效", 0, "invalid_stream", "",
                        requestId, false, false, ApiException.Recovery.GENERAL));
            }

            if (cancel != null && cancel.isCanceled()) {
                return StreamResultHolder.canceled();
            }
            if (streamError[0] != null) {
                return Models.StreamResult.failed(streamError[0]);
            }
            if (completed[0]) {
                return Models.StreamResult.completed();
            }
            return Models.StreamResult.failed(new ApiException("连接中断，未收到 response.completed", 0,
                    "stream_interrupted", "", requestId, false, false, ApiException.Recovery.RETRY_LATER));
        } catch (ApiException e) {
            if (cancel != null && cancel.isCanceled()) {
                return StreamResultHolder.canceled();
            }
            throw e;
        } catch (IOException e) {
            if (cancel != null && cancel.isCanceled()) {
                return StreamResultHolder.canceled();
            }
            String msg = e instanceof java.net.SocketTimeoutException
                    ? "读取响应超时，未收到完整回复" : "连接中断，未收到完整回复";
            return Models.StreamResult.failed(new ApiException(msg, 0, "stream_interrupted", "", requestId,
                    false, true, ApiException.Recovery.RETRY_LATER));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static ApiException failedEventError(JSONObject event, String requestId) {
        JSONObject response = event.optJSONObject("response");
        JSONObject err = response == null ? null : response.optJSONObject("error");
        if (err == null) err = event.optJSONObject("error");
        String code = err == null ? "" : err.optString("code", "");
        String message = err == null ? "" : err.optString("message", "");
        String param = err == null ? "" : err.optString("param", "");
        if (code.isEmpty()) code = "response_failed";
        if (message.isEmpty()) message = "响应失败";
        int status = ApiException.statusForCode(code);
        return new ApiException(message, status, code, param, requestId, false, false,
                ApiException.recoveryFor(code, status, false));
    }

    private static ApiException incompleteEventError(JSONObject event, String requestId) {
        JSONObject response = event.optJSONObject("response");
        String reason = "";
        if (response != null) {
            JSONObject details = response.optJSONObject("incomplete_details");
            if (details != null) reason = details.optString("reason", "");
        }
        String message = reason.isEmpty() ? "响应未完成" : "响应未完成（" + reason + "）";
        return new ApiException(message, 0, "response_incomplete", reason, requestId, false, false,
                ApiException.Recovery.GENERAL);
    }

    private static final class StreamAbort extends RuntimeException {
    }

    private static final class StreamFormatException extends IOException {
        StreamFormatException(String message) {
            super(message);
        }
    }

    private static final class StreamResultHolder {
        static Models.StreamResult canceled() {
            return Models.StreamResult.failed(new ApiException("已停止生成", 0, "canceled", "", "", false,
                    false, ApiException.Recovery.GENERAL));
        }
    }
}
