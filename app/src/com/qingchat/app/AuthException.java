package com.qingchat.app;

/** 登录、授权码交换、ID token 校验或令牌续期中的错误。 */
final class AuthException extends Exception {
    final String code;
    final boolean reauthRequired;

    AuthException(String message, String code, boolean reauthRequired) {
        super(message == null ? "" : message);
        this.code = code == null ? "" : code;
        this.reauthRequired = reauthRequired;
    }

    AuthException(String message, String code) {
        this(message, code, false);
    }
}
