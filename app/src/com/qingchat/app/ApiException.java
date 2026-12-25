package com.qingchat.app;

/** 结构化错误：保留 HTTP 状态、机器可读 code、param、request ID，不携带任何令牌。 */
final class ApiException extends Exception {

    enum Recovery {
        REAUTH,
        USAGE_LIMIT,
        NOT_ELIGIBLE,
        RETRY_LATER,
        FIX_REQUEST,
        ROUTE_UNSUPPORTED,
        SCOPE_NOT_AUTHORIZED,
        POLICY_RESTRICTED,
        GENERAL
    }

    final int httpStatus;
    final String code;
    final String param;
    final String requestId;
    final boolean beforeStream;
    final boolean network;
    final Recovery recovery;

    ApiException(String message, int httpStatus, String code, String param, String requestId,
                 boolean beforeStream, boolean network, Recovery recovery) {
        super(message == null ? "" : message);
        this.httpStatus = httpStatus;
        this.code = code == null ? "" : code;
        this.param = param == null ? "" : param;
        this.requestId = requestId == null ? "" : requestId;
        this.beforeStream = beforeStream;
        this.network = network;
        this.recovery = recovery == null ? Recovery.GENERAL : recovery;
    }

    static ApiException network(String message) {
        return new ApiException(message, 0, "network_error", "", "", true, true, Recovery.RETRY_LATER);
    }

    static ApiException protocol(String message, boolean beforeStream) {
        return new ApiException(message, 0, "invalid_response", "", "", beforeStream, false, Recovery.GENERAL);
    }

    static Recovery recoveryFor(String code, int status, boolean beforeStream) {
        if (code != null) {
            switch (code) {
                case "subscription_sharing_usage_limit_exceeded":
                    return Recovery.USAGE_LIMIT;
                case "subscription_sharing_user_not_eligible":
                    return Recovery.NOT_ELIGIBLE;
                case "subscription_sharing_usage_unavailable":
                case "subscription_sharing_user_unavailable":
                    return Recovery.RETRY_LATER;
                case "subscription_sharing_unsupported_capability":
                    return Recovery.FIX_REQUEST;
                case "subscription_sharing_route_not_supported":
                    return Recovery.ROUTE_UNSUPPORTED;
                case "subscription_sharing_invalid_user":
                    return Recovery.REAUTH;
                case "chatpass_v2_scope_not_authorized":
                case "chatpass_v2_invalid_authorization_context":
                    return Recovery.SCOPE_NOT_AUTHORIZED;
                default:
                    break;
            }
        }
        if (status == 401) return Recovery.REAUTH;
        if (status == 503) return Recovery.RETRY_LATER;
        if (status == 403 && beforeStream) return Recovery.POLICY_RESTRICTED;
        return Recovery.GENERAL;
    }

    // 避免拼写错误在各处重复；值仍为 RETRY_LATER。
    private static final Recovery RETRY_LATER_ALIAS = Recovery.RETRY_LATER;

    static int statusForCode(String code) {
        if (code == null) return 0;
        switch (code) {
            case "subscription_sharing_usage_limit_exceeded":
                return 429;
            case "subscription_sharing_user_not_eligible":
            case "subscription_sharing_route_not_supported":
            case "chatpass_v2_scope_not_authorized":
            case "chatpass_v2_invalid_authorization_context":
                return 403;
            case "subscription_sharing_usage_unavailable":
            case "subscription_sharing_user_unavailable":
                return 503;
            case "subscription_sharing_unsupported_capability":
                return 400;
            case "subscription_sharing_invalid_user":
                return 401;
            default:
                return 0;
        }
    }
}
