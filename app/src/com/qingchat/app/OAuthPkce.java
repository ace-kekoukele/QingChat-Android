package com.qingchat.app;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sign in with ChatGPT（开源客户端动态注册）授权请求与回调校验的纯逻辑。
 * 官方文档：https://developers.openai.com/siwc/token-sharing-open-source/sign-in
 */
final class OAuthPkce {

    static final String ISSUER = "https://auth.openai.com";
    static final String RESOURCE = "https://api.openai.com/v1";
    static final String DYNAMIC_CLIENT_ID = "dynamic_agent_client";
    static final String AGENT_NAME = "GPT";
    static final String REDIRECT_PATH = "/auth/callback";
    static final String REDIRECT_HOST = "127.0.0.1";
    static final String USAGE_URL = "https://chatgpt.com/settings/usage";

    static final String SCOPE_OPENID = "openid";
    static final String SCOPE_PROFILE = "profile";
    static final String SCOPE_EMAIL = "email";
    static final String SCOPE_OFFLINE = "offline_access";
    static final String SCOPE_RESOURCE = "resource.invoke";
    static final String SCOPE_DIRECT = "chatgpt.tokens.use.direct";

    static final String FULL_SCOPES = SCOPE_OPENID + " " + SCOPE_PROFILE + " " + SCOPE_EMAIL + " "
            + SCOPE_OFFLINE + " " + SCOPE_RESOURCE + " " + SCOPE_DIRECT;

    static final long AUTH_TTL_MS = 10 * 60 * 1000L;
    static final long AUTH_MAX_TTL_MS = 15 * 60 * 1000L;

    private static final SecureRandom RANDOM = new SecureRandom();

    private OAuthPkce() {
    }

    static String randomToken(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String pkceChallenge(String verifier) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String redirectUriForPort(int port) {
        if (port <= 0 || port > 65535) throw new IllegalArgumentException("invalid port");
        return "http://" + REDIRECT_HOST + ":" + port + REDIRECT_PATH;
    }

    static Models.PendingAuth createPending(boolean newRegistration, String existingClientId,
                                            String existingSubject, boolean forceConsent,
                                            String redirectUri, long nowMs) {
        Models.PendingAuth p = new Models.PendingAuth();
        p.state = randomToken(32);
        p.nonce = randomToken(32);
        p.codeVerifier = randomToken(64);
        p.redirectUri = redirectUri;
        p.newRegistration = newRegistration;
        p.forceConsent = forceConsent && !newRegistration;
        p.existingClientId = newRegistration ? "" : (existingClientId == null ? "" : existingClientId);
        p.existingSubject = newRegistration ? "" : (existingSubject == null ? "" : existingSubject);
        p.createdAtMs = nowMs;
        p.expiresAtMs = nowMs + AUTH_TTL_MS;
        return p;
    }

    static String buildAuthorizationUrl(Endpoints endpoints, Models.PendingAuth pending, String hostId,
                                        String idTokenHint, String email) {
        if (hostId == null || hostId.trim().isEmpty()) {
            throw new IllegalArgumentException("ext_agent_host_id is required");
        }
        if (pending == null) throw new IllegalArgumentException("pending auth is required");
        Map<String, String> params = new LinkedHashMap<>();
        if (pending.newRegistration) {
            params.put("client_id", DYNAMIC_CLIENT_ID);
            params.put("agent_name_hint", AGENT_NAME);
            params.put("ext_agent_host_id", hostId);
        } else {
            if (pending.existingClientId == null || pending.existingClientId.isEmpty()
                    || DYNAMIC_CLIENT_ID.equals(pending.existingClientId)) {
                throw new IllegalArgumentException("saved issued client_id is required for reauthorization");
            }
            params.put("client_id", pending.existingClientId);
            params.put("ext_agent_host_id", hostId);
            if (idTokenHint != null && !idTokenHint.isEmpty()) {
                params.put("id_token_hint", idTokenHint);
            }
            if (email != null && !email.isEmpty()) {
                params.put("login_hint", email);
            }
            if (pending.forceConsent) {
                params.put("prompt", "consent");
            }
        }
        params.put("response_type", "code");
        params.put("redirect_uri", pending.redirectUri);
        params.put("scope", FULL_SCOPES);
        params.put("resource", RESOURCE);
        params.put("state", pending.state);
        params.put("nonce", pending.nonce);
        params.put("code_challenge_method", "S256");
        params.put("code_challenge", pkceChallenge(pending.codeVerifier));

        StringBuilder url = new StringBuilder(endpoints.authorizationEndpoint);
        url.append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (!first) url.append('&');
            first = false;
            url.append(encode(e.getKey())).append('=').append(encode(e.getValue()));
        }
        return url.toString();
    }

    static Models.CallbackResult parseCallback(String rawQuery, Models.PendingAuth pending, long nowMs)
            throws AuthException {
        if (pending == null) throw new AuthException("登录事务不存在", "missing_transaction");
        if (nowMs > pending.expiresAtMs) {
            throw new AuthException("登录已超时，请重新开始", "expired_transaction");
        }
        Map<String, String> params;
        try {
            params = parseQueryStrict(rawQuery);
        } catch (IllegalArgumentException e) {
            throw new AuthException("回调参数格式无效", "invalid_callback");
        }
        String state = params.get("state");
        if (!constantTimeEquals(state, pending.state)) {
            throw new AuthException("state 校验失败，登录已中止", "state_mismatch");
        }
        String error = params.get("error");
        if (error != null && !error.isEmpty()) {
            String description = params.get("error_description");
            if ("access_denied".equals(error)) {
                throw new AuthException("你已取消授权（access_denied）", "access_denied");
            }
            String msg = "授权未完成：" + error + (description == null || description.isEmpty() ? "" : "（" + description + "）");
            throw new AuthException(msg, "oauth_" + error);
        }
        String code = params.get("code");
        if (code == null || code.trim().isEmpty()) {
            throw new AuthException("回调缺少授权码", "missing_code");
        }
        String callbackClientId = params.get("client_id");
        String clientId;
        if (pending.newRegistration) {
            if (!isValidIssuedClientId(callbackClientId)) {
                throw new AuthException("新注册回调未返回有效的 issued client_id，注册未完成", "missing_issued_client_id");
            }
            clientId = callbackClientId;
        } else {
            if (callbackClientId != null && !callbackClientId.isEmpty()
                    && !constantTimeEquals(callbackClientId, pending.existingClientId)) {
                throw new AuthException("回调中的 client_id 与已保存的注册不一致，已拒绝", "client_id_mismatch");
            }
            clientId = pending.existingClientId;
        }
        return new Models.CallbackResult(code, clientId, params.get("scope"), pending.state);
    }

    static boolean isValidIssuedClientId(String clientId) {
        if (clientId == null || clientId.isEmpty() || clientId.length() > 512) return false;
        if (DYNAMIC_CLIENT_ID.equals(clientId)) return false;
        for (int i = 0; i < clientId.length(); i++) {
            char c = clientId.charAt(i);
            if (c <= 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    static Map<String, String> parseQueryStrict(String rawQuery) {
        Map<String, String> out = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return out;
        String[] parts = rawQuery.split("&", -1);
        for (String part : parts) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String rawKey = eq < 0 ? part : part.substring(0, eq);
            String rawValue = eq < 0 ? "" : part.substring(eq + 1);
            String key;
            String value;
            try {
                key = URLDecoder.decode(rawKey, "UTF-8");
                value = URLDecoder.decode(rawValue, "UTF-8");
            } catch (java.io.UnsupportedEncodingException e) {
                throw new IllegalArgumentException("UTF-8 unavailable");
            }
            if (out.containsKey(key)) {
                throw new IllegalArgumentException("duplicate parameter: " + key);
            }
            out.put(key, value);
        }
        return out;
    }

    static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 unavailable", e);
        }
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
