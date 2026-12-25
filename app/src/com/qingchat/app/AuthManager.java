package com.qingchat.app;

import android.content.Context;

import java.io.IOException;
import java.util.List;

/**
 * 登录与凭据生命周期：
 * - 首次动态注册使用 client_id=dynamic_agent_client + agent_name_hint=GPT + 稳定 host ID；
 * - 回调后校验 state，使用 issued client_id 交换授权码；
 * - 用官方 JWKS 校验 ID token（RS256 / iss / aud / exp / iat / nonce / sub）；
 * - 只在身份与令牌全部验证通过后才写入保险箱，新登录不污染当前账号；
 * - 续期串行化，按 rotating refresh token 原子替换；终止性错误清除令牌并保留账号映射。
 */
final class AuthManager {

    static final class AuthAttempt {
        final Models.PendingAuth pending;
        final LoopbackServer server;
        final String url;
        final Models.Account existing;

        AuthAttempt(Models.PendingAuth pending, LoopbackServer server, String url, Models.Account existing) {
            this.pending = pending;
            this.server = server;
            this.url = url;
            this.existing = existing;
        }

        void cancel() {
            server.close();
        }
    }

    private final Endpoints endpoints;
    private final CredentialStore store;
    private final TokenClient tokenClient;
    private final Object refreshLock = new Object();
    private final Object attemptLock = new Object();
    private AuthAttempt currentAttempt;
    private String retainedIssuedClientId = "";

    AuthManager(Context context, Endpoints endpoints) {
        this.endpoints = endpoints == null ? Endpoints.PRODUCTION : endpoints;
        this.store = new CredentialStore(context);
        this.tokenClient = new TokenClient(this.endpoints);
    }

    CredentialStore store() {
        return store;
    }

    String getHostId() {
        return store.getHostId();
    }

    Models.Account getActiveAccount() {
        return store.getActiveAccount();
    }

    List<Models.Account> getAccounts() {
        return store.getAccounts();
    }

    String getLoadWarning() {
        return store.getLoadWarning();
    }

    /**
     * 绑定 127.0.0.1 临时端口、生成一次性 state/nonce/PKCE，并构造授权 URL。必须在打开浏览器之前调用。
     * existing 为 null 表示注册新账号；若此前新注册的 code exchange 返回 invalid_grant，则沿用已签发的 client_id。
     */
    AuthAttempt createAttempt(Models.Account existing, boolean forceConsent) throws AuthException {
        synchronized (attemptLock) {
            if (currentAttempt != null) {
                currentAttempt.cancel();
                currentAttempt = null;
            }
            String savedClientId = existing != null ? existing.clientId : retainedIssuedClientId;
            boolean newRegistration = savedClientId == null || savedClientId.isEmpty();
            if (!newRegistration && !OAuthPkce.isValidIssuedClientId(savedClientId)) {
                throw new AuthException("保存的 client_id 无效，无法重新登录", "invalid_client_id");
            }
            LoopbackServer server = null;
            try {
                server = new LoopbackServer();
                long now = System.currentTimeMillis();
                Models.PendingAuth pending = OAuthPkce.createPending(
                        newRegistration,
                        newRegistration ? "" : savedClientId,
                        existing != null ? existing.subject : "",
                        forceConsent,
                        server.getRedirectUri(),
                        now);
                String hostId = store.getHostId();
                String url = OAuthPkce.buildAuthorizationUrl(endpoints, pending, hostId,
                        existing != null ? existing.idToken : "",
                        existing != null ? existing.email : "");
                AuthAttempt attempt = new AuthAttempt(pending, server, url, existing);
                currentAttempt = attempt;
                return attempt;
            } catch (IOException e) {
                if (server != null) server.close();
                throw new AuthException("无法启动本地登录回调监听，请重试", "loopback_bind_failed");
            } catch (RuntimeException e) {
                if (server != null) server.close();
                throw new AuthException("无法创建登录请求，请重试", "auth_setup_failed");
            }
        }
    }

    void cancelAttempt(AuthAttempt attempt) {
        if (attempt != null) attempt.cancel();
        synchronized (attemptLock) {
            if (currentAttempt == attempt) currentAttempt = null;
        }
    }

    void cancelCurrentAttempt() {
        synchronized (attemptLock) {
            if (currentAttempt != null) {
                currentAttempt.cancel();
                currentAttempt = null;
            }
        }
    }

    /** 等待浏览器回调、交换授权码、校验 ID token，并在全部成功后保存/激活账号。 */
    Models.AuthResult completeAttempt(AuthAttempt attempt) throws AuthException {
        try {
            long remaining = Math.max(1000L, attempt.pending.expiresAtMs - System.currentTimeMillis() + 1000L);
            String rawQuery = attempt.server.awaitCallback(remaining);
            Models.CallbackResult callback = OAuthPkce.parseCallback(rawQuery, attempt.pending,
                    System.currentTimeMillis());

            Models.TokenResponse tokens;
            try {
                tokens = tokenClient.exchangeCode(callback.code, callback.clientId,
                        attempt.pending.codeVerifier, attempt.pending.redirectUri);
            } catch (ApiException e) {
                if ("invalid_grant".equalsIgnoreCase(e.code)) {
                    // 丢弃该授权码；下一次重新授权沿用回调签发的 client_id，不再使用 dynamic_agent_client。
                    retainedIssuedClientId = callback.clientId;
                    throw new AuthException("授权码已失效，请重试（将沿用已签发的客户端 ID）", "invalid_grant");
                }
                if ("invalid_client".equalsIgnoreCase(e.code)) {
                    throw new AuthException("客户端配置无效（invalid_client），无法完成登录", "invalid_client");
                }
                throw new AuthException("授权码交换失败：" + e.getMessage(), e.code);
            }

            Models.VerifiedIdentity identity = verifyWithJwks(tokens.idToken, attempt.pending.nonce,
                    callback.clientId);

            if (!attempt.pending.newRegistration && attempt.pending.existingSubject != null
                    && !attempt.pending.existingSubject.isEmpty()
                    && !OAuthPkce.constantTimeEquals(identity.subject, attempt.pending.existingSubject)) {
                throw new AuthException("登录的 ChatGPT 账号与所选账号不一致，未替换本地凭据", "subject_mismatch");
            }

            // 同一 client_id 不允许绑定到不同 subject，避免混合两个注册的令牌。
            for (Models.Account saved : store.getAccounts()) {
                if (saved.clientId.equals(callback.clientId)
                        && !OAuthPkce.constantTimeEquals(saved.subject, identity.subject)) {
                    throw new AuthException("该 client_id 已绑定其他账号，已拒绝合并", "client_id_conflict");
                }
            }

            String key = Models.accountKey(identity.subject, callback.clientId);
            Models.Account previous = store.findAccount(key);
            Models.Account account = new Models.Account();
            account.key = key;
            account.subject = identity.subject;
            account.clientId = callback.clientId;
            account.issuer = identity.issuer;
            account.email = !identity.email.isEmpty() ? identity.email
                    : (previous != null ? previous.email : (attempt.existing != null ? attempt.existing.email : ""));
            account.label = chooseLabel(account.email, key, callback.clientId, previous, attempt.existing);
            account.hostId = store.getHostId();
            account.idToken = tokens.idToken;
            account.accessToken = tokens.accessToken;
            account.refreshToken = tokens.refreshToken;
            account.tokenType = tokens.tokenType;
            account.expiresInSec = tokens.expiresInSec;
            account.expiresAtMs = tokens.expiresAtMs;
            account.scopes = tokens.scopes;
            account.savedAt = tokens.savedAt;
            account.earliestRefreshAt = tokens.earliestRefreshAt;
            account.lastUsedAtMs = System.currentTimeMillis();

            synchronized (attemptLock) {
                if (currentAttempt != attempt) throw new AuthException("登录已取消", "canceled");
                store.upsertAndActivate(account);
                retainedIssuedClientId = "";
            }
            return new Models.AuthResult(account, account.planEnabled(), attempt.existing == null);
        } finally {
            attempt.server.close();
            synchronized (attemptLock) {
                if (currentAttempt == attempt) currentAttempt = null;
            }
        }
    }

    private String chooseLabel(String email, String key, String clientId, Models.Account previous,
                               Models.Account existing) {
        if (previous != null && previous.label != null && !previous.label.trim().isEmpty()) {
            return previous.label;
        }
        if (existing != null && existing.label != null && !existing.label.trim().isEmpty()) {
            return existing.label;
        }
        String base = email != null && !email.trim().isEmpty() ? email.trim() : "ChatGPT 账号";
        String candidate = base;
        boolean duplicate = false;
        for (Models.Account saved : store.getAccounts()) {
            if (!saved.key.equals(key) && candidate.equals(saved.label)) {
                duplicate = true;
                break;
            }
        }
        if (duplicate) {
            String suffix = clientId.length() <= 6 ? clientId : clientId.substring(clientId.length() - 6);
            candidate = base + " · " + suffix;
        }
        return candidate;
    }

    private Models.VerifiedIdentity verifyWithJwks(String idToken, String nonce, String clientId)
            throws AuthException {
        String jwks = fetchJwks();
        try {
            return JwtValidator.verifyIdToken(idToken, nonce, clientId, jwks, System.currentTimeMillis() / 1000L);
        } catch (AuthException e) {
            if ("unknown_signing_key".equals(e.code)) {
                // 密钥轮换：重新拉取一次 JWKS 再验证。
                jwks = fetchJwks();
                return JwtValidator.verifyIdToken(idToken, nonce, clientId, jwks,
                        System.currentTimeMillis() / 1000L);
            }
            throw new AuthException("身份校验失败：" + e.getMessage(), e.code);
        }
    }

    private String fetchJwks() throws AuthException {
        try {
            return Http.getJson(endpoints.jwksUri, null, Http.JSON_READ_TIMEOUT_MS).toString();
        } catch (ApiException e) {
            throw new AuthException("无法获取官方 JWKS 校验身份，请检查网络后重试", "jwks_unavailable");
        }
    }

    /**
     * 在到期前刷新 access token；同一会话的刷新由 refreshLock 串行化。
     * 网络/5xx 保留凭据；终止性 refresh 错误清除令牌并要求用已保存的 client_id 重新登录。
     */
    Models.Account refreshIfNeeded(Models.Account account, boolean force)
            throws ApiException, AuthException {
        if (account == null) throw new AuthException("尚未登录", "not_signed_in", true);
        synchronized (refreshLock) {
            Models.Account latest = store.findAccount(account.key);
            if (latest == null) throw new AuthException("账号记录不存在，请重新登录", "account_not_found", true);
            if (!latest.hasTokens()) {
                throw new AuthException("登录已失效，请重新登录", "reauth_required", true);
            }
            long now = System.currentTimeMillis();
            if (!force && !latest.accessToken.isEmpty() && latest.expiresAtMs - now > 120_000L) {
                return latest;
            }
            if (latest.refreshToken.isEmpty()) {
                clearTokensOrThrow(latest.key);
                throw new AuthException("登录已过期且没有续期令牌，请重新登录", "reauth_required", true);
            }
            Models.TokenResponse tokens;
            try {
                tokens = tokenClient.refresh(latest.clientId, latest.refreshToken);
            } catch (ApiException e) {
                if (TokenClient.isTerminalRefreshError(e)) {
                    clearTokensOrThrow(latest.key);
                    throw new AuthException("登录已失效，请重新登录", e.code, true);
                }
                if (TokenClient.isInvalidClient(e)) {
                    throw new AuthException("客户端配置无效（invalid_client），未清除本地凭据", "invalid_client", false);
                }
                throw e;
            }
            // 按官方要求一起替换 access token、过期时间、授权范围与 rotating refresh token；保留 id_token 作为登录提示。
            latest.accessToken = tokens.accessToken;
            latest.refreshToken = tokens.refreshToken;
            latest.expiresInSec = tokens.expiresInSec;
            latest.expiresAtMs = tokens.expiresAtMs;
            latest.scopes = tokens.scopes;
            latest.tokenType = tokens.tokenType;
            latest.savedAt = tokens.savedAt;
            latest.earliestRefreshAt = tokens.earliestRefreshAt;
            latest.lastUsedAtMs = now;
            store.updateAccount(latest);
            return store.findAccount(latest.key);
        }
    }

    private void clearTokensOrThrow(String key) throws AuthException {
        try {
            store.clearTokens(key);
        } catch (AuthException e) {
            throw new AuthException("登录已失效，但本地凭据清理失败，请重试", "vault_save_failed", true);
        }
    }

    Models.SignOutResult signOut(Models.Account account) throws AuthException {
        if (account == null) return new Models.SignOutResult(true, "未登录");
        synchronized (refreshLock) {
            Models.Account latest = store.findAccount(account.key);
            if (latest == null) return new Models.SignOutResult(true, "账号记录不存在");
            Models.SignOutResult result = tokenClient.revoke(latest.clientId, latest.refreshToken);
            clearTokensOrThrow(latest.key);
            return result;
        }
    }

    void setActive(String key) throws AuthException {
        store.setActive(key);
    }
}
