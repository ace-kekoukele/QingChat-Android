package com.qingchat.app;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** OAuth 令牌交换、刷新与撤销。公共客户端，无 client secret；只使用 issued client_id。 */
final class TokenClient {

    private static final Set<String> TERMINAL_REFRESH_CODES = new HashSet<>(Arrays.asList(
            "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
            "refresh_token_invalidated", "refresh_token_reused"));

    private final Endpoints endpoints;

    TokenClient(Endpoints endpoints) {
        this.endpoints = endpoints == null ? Endpoints.PRODUCTION : endpoints;
    }

    Models.TokenResponse exchangeCode(String code, String clientId, String codeVerifier,
                                      String redirectUri) throws ApiException, AuthException {
        if (!OAuthPkce.isValidIssuedClientId(clientId)) {
            throw new AuthException("缺少有效的 issued client_id，无法交换授权码", "invalid_client_id");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("client_id", clientId);
        form.put("code", code);
        form.put("code_verifier", codeVerifier);
        form.put("redirect_uri", redirectUri);
        form.put("resource", OAuthPkce.RESOURCE);
        JSONObject response = Http.postFormJson(endpoints.tokenEndpoint, form, Http.JSON_READ_TIMEOUT_MS);
        return parseTokenResponse(response, true, false, System.currentTimeMillis());
    }

    Models.TokenResponse refresh(String clientId, String refreshToken) throws ApiException, AuthException {
        if (!OAuthPkce.isValidIssuedClientId(clientId)) {
            throw new AuthException("保存的 client_id 无效，请重新登录", "invalid_client_id", true);
        }
        if (refreshToken == null || refreshToken.isEmpty()) {
            throw new AuthException("没有可用的续期令牌，请重新登录", "missing_refresh_token", true);
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("client_id", clientId);
        form.put("refresh_token", refreshToken);
        form.put("resource", OAuthPkce.RESOURCE);
        // 按官方文档省略 scope，以保留原有授权范围。
        JSONObject response = Http.postFormJson(endpoints.tokenEndpoint, form, Http.JSON_READ_TIMEOUT_MS);
        return parseTokenResponse(response, false, true, System.currentTimeMillis());
    }

    static Models.TokenResponse parseTokenResponse(JSONObject response, boolean requireIdToken,
                                                   boolean requireRefreshToken, long nowMs)
            throws AuthException {
        if (response == null) throw new AuthException("令牌响应为空", "invalid_token_response");
        Models.TokenResponse t = new Models.TokenResponse();
        t.accessToken = response.optString("access_token", "");
        t.refreshToken = response.optString("refresh_token", "");
        t.idToken = response.optString("id_token", "");
        t.tokenType = response.optString("token_type", "Bearer");
        t.scope = response.optString("scope", "");
        Object earliest = response.opt("earliest_refresh_at");
        t.earliestRefreshAt = earliest == null || earliest == JSONObject.NULL ? "" : String.valueOf(earliest);
        t.savedAt = Instant.ofEpochMilli(nowMs).toString();

        if (t.accessToken.trim().isEmpty()) {
            throw new AuthException("令牌响应缺少 access_token", "invalid_token_response");
        }
        if (requireIdToken && t.idToken.trim().isEmpty()) {
            throw new AuthException("令牌响应缺少 id_token", "invalid_token_response");
        }
        if (requireRefreshToken && t.refreshToken.trim().isEmpty()) {
            throw new AuthException("令牌响应缺少 refresh_token", "invalid_token_response");
        }
        if (!t.tokenType.isEmpty() && !"Bearer".equalsIgnoreCase(t.tokenType)) {
            throw new AuthException("不支持的 token_type", "invalid_token_response");
        }
        if (!"Bearer".equalsIgnoreCase(t.tokenType)) t.tokenType = "Bearer";
        Object exp = response.opt("expires_in");
        if (!(exp instanceof Number) || ((Number) exp).longValue() <= 0) {
            throw new AuthException("令牌响应缺少有效的 expires_in", "invalid_token_response");
        }
        t.expiresInSec = ((Number) exp).longValue();
        if (t.scope.trim().isEmpty()) {
            throw new AuthException("令牌响应缺少 scope", "invalid_token_response");
        }
        t.scopes = parseScopes(t.scope);
        t.expiresAtMs = nowMs + t.expiresInSec * 1000L;
        return t;
    }

    static Set<String> parseScopes(String scope) {
        Set<String> set = new LinkedHashSet<>();
        if (scope == null) return set;
        for (String s : scope.trim().split("\\s+")) {
            if (!s.isEmpty()) set.add(s);
        }
        return set;
    }

    static boolean isTerminalRefreshError(ApiException e) {
        if (e == null) return false;
        return TERMINAL_REFRESH_CODES.contains(lower(e.code));
    }

    static boolean isInvalidClient(ApiException e) {
        return e != null && "invalid_client".equalsIgnoreCase(e.code);
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 使用 discovery 文档中的 revocation_endpoint 撤销 refresh token；网络/5xx 做有界退避重试。
     * 只有确认 HTTP 200（含空响应）才算远程撤销成功。
     */
    Models.SignOutResult revoke(String clientId, String refreshToken) {
        if (refreshToken == null || refreshToken.isEmpty()) {
            return new Models.SignOutResult(true, "没有续期令牌需要撤销");
        }
        String revocationEndpoint = resolveRevocationEndpoint();
        Map<String, String> form = new LinkedHashMap<>();
        form.put("token", refreshToken);
        form.put("token_type_hint", "refresh_token");
        form.put("client_id", clientId);

        ApiException last = null;
        long[] delays = {500L, 1500L};
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Http.postFormExpectEmpty200(revocationEndpoint, form, Http.JSON_READ_TIMEOUT_MS);
                return new Models.SignOutResult(true, "远程会话已撤销");
            } catch (ApiException e) {
                last = e;
                boolean retryable = e.network || e.httpStatus == 0 || e.httpStatus >= 500;
                if (!retryable || attempt == delays.length) break;
                try {
                    Thread.sleep(delays[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        String reason = last == null ? "未知错误" : (last.code.isEmpty() ? "HTTP " + last.httpStatus : last.code);
        return new Models.SignOutResult(false, "远程撤销未确认（" + reason + "）");
    }

    private String resolveRevocationEndpoint() {
        try {
            JSONObject discovery = Http.getJson(endpoints.discoveryUri, null, Http.JSON_READ_TIMEOUT_MS);
            String issuer = discovery.optString("issuer", "");
            if (OAuthPkce.ISSUER.equals(issuer)) {
                String candidate = discovery.optString("revocation_endpoint", "");
                if (isAllowedRevocationUrl(candidate)) return candidate;
            }
        } catch (ApiException ignored) {
            // 回退到固定的官方撤销端点（仅当它本身通过校验）。
        }
        if (isAllowedRevocationUrl(endpoints.revocationFallback)) return endpoints.revocationFallback;
        return endpoints.revocationFallback;
    }

    private boolean isAllowedRevocationUrl(String candidate) {
        if (candidate == null || candidate.isEmpty()) return false;
        try {
            URI uri = new URI(candidate);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (host == null) return false;
            if (endpoints == Endpoints.PRODUCTION) {
                return "https".equalsIgnoreCase(scheme) && "auth.openai.com".equalsIgnoreCase(host);
            }
            boolean local = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
            return local && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme));
        } catch (Exception e) {
            return false;
        }
    }
}
