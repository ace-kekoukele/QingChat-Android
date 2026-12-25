package com.qingchat.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 应用内的数据模型；全部为纯 Java，便于在主机 JVM 上做单元测试。 */
final class Models {

    static final String ROLE_USER = "user";
    static final String ROLE_ASSISTANT = "assistant";

    static final String STATUS_DONE = "done";
    static final String STATUS_STREAMING = "streaming";
    static final String STATUS_STOPPED = "stopped";
    static final String STATUS_ERROR = "error";

    private Models() {
    }

    /** 同一 ChatGPT 账号身份 + 同一 issued client ID 才属于同一条注册记录。 */
    static String accountKey(String subject, String clientId) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((subject + "\n" + clientId).getBytes(StandardCharsets.UTF_8));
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

    static final class Account {
        String key = "";
        String label = "";
        String email = "";
        String issuer = "";
        String subject = "";
        String clientId = "";
        String hostId = "";
        String idToken = "";
        String accessToken = "";
        String refreshToken = "";
        String tokenType = "Bearer";
        long expiresInSec = 0;
        long expiresAtMs = 0;
        Set<String> scopes = new LinkedHashSet<>();
        String savedAt = "";
        String earliestRefreshAt = "";
        long lastUsedAtMs = 0;

        boolean hasTokens() {
            return !accessToken.isEmpty() || !refreshToken.isEmpty() || !idToken.isEmpty();
        }

        boolean hasRefreshToken() {
            return !refreshToken.isEmpty();
        }

        boolean planEnabled() {
            return scopes != null && scopes.contains(OAuthPkce.SCOPE_DIRECT);
        }

        String displayLabel() {
            if (label != null && !label.trim().isEmpty()) return label;
            if (email != null && !email.trim().isEmpty()) return email;
            return "ChatGPT 账号";
        }

        Account snapshot() {
            Account a = new Account();
            a.key = key;
            a.label = label;
            a.email = email;
            a.issuer = issuer;
            a.subject = subject;
            a.clientId = clientId;
            a.hostId = hostId;
            a.idToken = idToken;
            a.accessToken = accessToken;
            a.refreshToken = refreshToken;
            a.tokenType = tokenType;
            a.expiresInSec = expiresInSec;
            a.expiresAtMs = expiresAtMs;
            a.scopes = new LinkedHashSet<>(scopes == null ? new LinkedHashSet<String>() : scopes);
            a.savedAt = savedAt;
            a.earliestRefreshAt = earliestRefreshAt;
            a.lastUsedAtMs = lastUsedAtMs;
            return a;
        }
    }

    static final class Message {
        String role = ROLE_USER;
        String content = "";
        final List<String> photos = new ArrayList<>();
        String status = STATUS_DONE;
        String errorTitle = "";
        String errorDetail = "";
        String errorCode = "";
        String requestId = "";
        String recovery = "";
        long createdAt = 0;

        Message() {
        }

        Message(String role, String content, String status, long createdAt) {
            this.role = role;
            this.content = content == null ? "" : content;
            this.status = status;
            this.createdAt = createdAt;
        }

        boolean isUser() {
            return ROLE_USER.equals(role);
        }
    }

    static final class Conversation {
        String id = "";
        String title = "新对话";
        long createdAt = 0;
        long updatedAt = 0;
        List<Message> messages = new ArrayList<>();

        Conversation copyShallow() {
            Conversation c = new Conversation();
            c.id = id;
            c.title = title;
            c.createdAt = createdAt;
            c.updatedAt = updatedAt;
            c.messages = new ArrayList<>(messages);
            return c;
        }
    }

    static final class ModelInfo {
        final String slug;
        final String displayName;
        final List<String> efforts;
        final String defaultEffort;

        ModelInfo(String slug, String displayName, List<String> efforts) {
            this(slug, displayName, efforts, "");
        }

        ModelInfo(String slug, String displayName, List<String> efforts, String defaultEffort) {
            this.slug = slug;
            this.displayName = displayName == null || displayName.trim().isEmpty() ? slug : displayName;
            this.efforts = java.util.Collections.unmodifiableList(new ArrayList<>(efforts));
            this.defaultEffort = resolveEffort(defaultEffort);
        }

        // Empty means the server default. Explicit "none" is a different selection.
        String resolveEffort(String choice) {
            return efforts.contains(choice) ? choice : "";
        }
    }

    static final class TokenResponse {
        String accessToken = "";
        String refreshToken = "";
        String idToken = "";
        String tokenType = "Bearer";
        long expiresInSec = 0;
        String scope = "";
        Set<String> scopes = new LinkedHashSet<>();
        String earliestRefreshAt = "";
        String savedAt = "";
        long expiresAtMs = 0;

        boolean hasScope(String scopeName) {
            return scopes != null && scopes.contains(scopeName);
        }
    }

    static final class VerifiedIdentity {
        String subject = "";
        String email = "";
        String issuer = "";
        String audience = "";
        long expiresAtSec = 0;
        long issuedAtSec = 0;
        String nonce = "";
        String sid = "";
    }

    static final class PendingAuth {
        String state = "";
        String nonce = "";
        String codeVerifier = "";
        String redirectUri = "";
        boolean newRegistration = false;
        boolean forceConsent = false;
        String existingClientId = "";
        String existingSubject = "";
        long createdAtMs = 0;
        long expiresAtMs = 0;
    }

    static final class CallbackResult {
        final String code;
        final String clientId;
        final String scope;
        final String state;

        CallbackResult(String code, String clientId, String scope, String state) {
            this.code = code;
            this.clientId = clientId;
            this.scope = scope;
            this.state = state;
        }
    }

    static final class AuthResult {
        final Account account;
        final boolean planEnabled;
        final boolean newRegistration;

        AuthResult(Account account, boolean planEnabled, boolean newRegistration) {
            this.account = account;
            this.planEnabled = planEnabled;
            this.newRegistration = newRegistration;
        }
    }

    static final class StreamResult {
        final boolean completed;
        final ApiException error;

        private StreamResult(boolean completed, ApiException error) {
            this.completed = completed;
            this.error = error;
        }

        static StreamResult completed() {
            return new StreamResult(true, null);
        }

        static StreamResult failed(ApiException error) {
            return new StreamResult(false, error);
        }
    }

    static final class SignOutResult {
        final boolean remoteConfirmed;
        final String message;

        SignOutResult(boolean remoteConfirmed, String message) {
            this.remoteConfirmed = remoteConfirmed;
            this.message = message == null ? "" : message;
        }
    }

    static final class ChatOutcome {
        Conversation conversation;
        Message assistant;
        String fullText = "";
        String status = STATUS_DONE;
        String errorTitle = "";
        String errorDetail = "";
        String errorCode = "";
        int httpStatus = 0;
        String requestId = "";
        ApiException.Recovery recovery = ApiException.Recovery.GENERAL;
        boolean reauthRequired = false;
        boolean usageLimit = false;
        boolean canceled = false;
    }
}
