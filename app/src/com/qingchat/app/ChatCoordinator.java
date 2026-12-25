package com.qingchat.app;

import android.os.Handler;

import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * 单会话流式推理协调器：负责到期刷新、401 单次刷新重试、503 有界退避、停止生成与结果归类。
 * 所有网络/等待都在后台线程；回调通过主线程 Handler 派发。
 */
final class ChatCoordinator {

    interface Callback {
        void onDelta(Models.Conversation conversation, Models.Message assistant, String delta);

        void onFinished(Models.ChatOutcome outcome);
    }

    private final AuthManager auth;
    private final ApiClient api;
    private final ExecutorService executor;
    private final Handler mainHandler;

    private CancelToken currentCancel;
    private Models.Conversation activeConversation;
    private Models.Message activeAssistant;
    private boolean streaming;

    ChatCoordinator(AuthManager auth, ApiClient api, ExecutorService executor, Handler mainHandler) {
        this.auth = auth;
        this.api = api;
        this.executor = executor;
        this.mainHandler = mainHandler;
    }

    boolean isStreaming() {
        return streaming;
    }

    Models.Conversation getActiveConversation() {
        return activeConversation;
    }

    void start(Models.Conversation conversation, Models.Message assistant,
               List<Models.Message> history, Models.ModelInfo model, String effort, Callback callback) {
        if (streaming) return;
        final CancelToken cancel = new CancelToken();
        streaming = true;
        currentCancel = cancel;
        activeConversation = conversation;
        activeAssistant = assistant;
        executor.execute(() -> runStream(conversation, assistant, history, model, effort, cancel, callback));
    }

    void stop() {
        CancelToken c = currentCancel;
        if (c != null) c.cancel();
    }

    private void runStream(Models.Conversation conversation, Models.Message assistant,
                           List<Models.Message> history, Models.ModelInfo model, String effort,
                           CancelToken cancel, Callback callback) {
        final StringBuilder full = new StringBuilder();
        Models.Account account;
        try {
            account = auth.refreshIfNeeded(auth.getActiveAccount(), false);
        } catch (AuthException e) {
            finish(callback, errorOutcome(conversation, assistant, full, authError(e)));
            return;
        } catch (ApiException e) {
            finish(callback, errorOutcome(conversation, assistant, full, e));
            return;
        }
        if (account == null) {
            finish(callback, errorOutcome(conversation, assistant, full, authError(
                    new AuthException("尚未登录，请先登录 ChatGPT 账号", "not_signed_in", true))));
            return;
        }
        if (!account.planEnabled()) {
            finish(callback, errorOutcome(conversation, assistant, full, scopeError()));
            return;
        }

        int retries503 = 0;
        boolean retried401 = false;
        while (true) {
            if (cancel.isCanceled()) {
                finish(callback, stoppedOutcome(conversation, assistant, full));
                return;
            }
            try {
                Models.StreamResult result = api.streamResponse(account.accessToken, account.key, model, effort, history,
                        delta -> {
                            if (cancel.isCanceled()) return;
                            full.append(delta);
                            mainHandler.post(() -> callback.onDelta(conversation, assistant, delta));
                        }, cancel);
                if (cancel.isCanceled()) {
                    finish(callback, stoppedOutcome(conversation, assistant, full));
                    return;
                }
                if (result.completed) {
                    finish(callback, doneOutcome(conversation, assistant, full));
                    return;
                }
                ApiException err = result.error;
                if (err != null && "canceled".equals(err.code)) {
                    finish(callback, stoppedOutcome(conversation, assistant, full));
                    return;
                }
                finish(callback, errorOutcome(conversation, assistant, full,
                        err == null ? ApiException.protocol("响应未完成", false) : err));
                return;
            } catch (ApiException e) {
                if (cancel.isCanceled()) {
                    finish(callback, stoppedOutcome(conversation, assistant, full));
                    return;
                }
                if (e.beforeStream && e.httpStatus == 401 && !retried401) {
                    retried401 = true;
                    try {
                        account = auth.refreshIfNeeded(account, true);
                    } catch (AuthException ae) {
                        finish(callback, errorOutcome(conversation, assistant, full, authError(ae)));
                        return;
                    } catch (ApiException ae) {
                        finish(callback, errorOutcome(conversation, assistant, full, ae));
                        return;
                    }
                    if (!account.planEnabled()) {
                        finish(callback, errorOutcome(conversation, assistant, full, scopeError()));
                        return;
                    }
                    continue;
                }
                boolean retryable = e.beforeStream && e.recovery == ApiException.Recovery.RETRY_LATER
                        && (e.httpStatus == 503 || e.httpStatus == 0 || e.network);
                if (retryable && retries503 < 2) {
                    retries503++;
                    if (!sleepInterruptible(retries503 == 1 ? 1000L : 2500L, cancel)) {
                        finish(callback, stoppedOutcome(conversation, assistant, full));
                        return;
                    }
                    continue;
                }
                finish(callback, errorOutcome(conversation, assistant, full, e));
                return;
            } catch (RuntimeException e) {
                if (cancel.isCanceled()) {
                    finish(callback, stoppedOutcome(conversation, assistant, full));
                    return;
                }
                finish(callback, errorOutcome(conversation, assistant, full,
                        new ApiException("发生未预期错误，请重试", 0, "unexpected_error", "", "", false,
                                false, ApiException.Recovery.GENERAL)));
                return;
            }
        }
    }

    private static boolean sleepInterruptible(long ms, CancelToken cancel) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (cancel.isCanceled()) return false;
            try {
                Thread.sleep(Math.min(100L, Math.max(1L, end - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !cancel.isCanceled();
    }

    private Models.ChatOutcome doneOutcome(Models.Conversation conv, Models.Message assistant, StringBuilder full) {
        Models.ChatOutcome o = baseOutcome(conv, assistant, full);
        o.status = Models.STATUS_DONE;
        return o;
    }

    private Models.ChatOutcome stoppedOutcome(Models.Conversation conv, Models.Message assistant, StringBuilder full) {
        Models.ChatOutcome o = baseOutcome(conv, assistant, full);
        o.status = Models.STATUS_STOPPED;
        o.canceled = true;
        return o;
    }

    private Models.ChatOutcome errorOutcome(Models.Conversation conv, Models.Message assistant,
                                            StringBuilder full, ApiException e) {
        Models.ChatOutcome o = baseOutcome(conv, assistant, full);
        o.status = Models.STATUS_ERROR;
        o.errorTitle = titleFor(e);
        o.errorDetail = e.getMessage() == null ? "" : e.getMessage();
        o.errorCode = e.code == null ? "" : e.code;
        o.httpStatus = e.httpStatus;
        o.requestId = e.requestId == null ? "" : e.requestId;
        o.recovery = e.recovery;
        o.usageLimit = e.recovery == ApiException.Recovery.USAGE_LIMIT;
        return o;
    }

    private Models.ChatOutcome errorOutcome(Models.Conversation conv, Models.Message assistant,
                                            StringBuilder full, AuthFailure f) {
        Models.ChatOutcome o = baseOutcome(conv, assistant, full);
        o.status = Models.STATUS_ERROR;
        o.errorTitle = f.title;
        o.errorDetail = f.detail;
        o.errorCode = f.code;
        o.recovery = f.recovery;
        o.reauthRequired = f.reauthRequired;
        return o;
    }

    private Models.ChatOutcome baseOutcome(Models.Conversation conv, Models.Message assistant,
                                           StringBuilder full) {
        Models.ChatOutcome o = new Models.ChatOutcome();
        o.conversation = conv;
        o.assistant = assistant;
        o.fullText = full.toString();
        return o;
    }

    private static final class AuthFailure {
        final String title;
        final String detail;
        final String code;
        final ApiException.Recovery recovery;
        final boolean reauthRequired;

        AuthFailure(String title, String detail, String code, ApiException.Recovery recovery,
                    boolean reauthRequired) {
            this.title = title;
            this.detail = detail;
            this.code = code;
            this.recovery = recovery;
            this.reauthRequired = reauthRequired;
        }
    }

    private static AuthFailure authError(AuthException e) {
        if (e.reauthRequired) {
            return new AuthFailure("需要重新登录", e.getMessage(), e.code,
                    ApiException.Recovery.REAUTH, true);
        }
        if ("invalid_client".equals(e.code)) {
            return new AuthFailure("客户端配置无效", e.getMessage(), e.code,
                    ApiException.Recovery.GENERAL, false);
        }
        return new AuthFailure("登录状态异常", e.getMessage(), e.code,
                ApiException.Recovery.GENERAL, false);
    }

    private static ApiException scopeError() {
        return new ApiException("当前登录未授予 chatgpt.tokens.use.direct，无法使用会员额度。请重新授权。",
                403, "plan_scope_missing", "", "", true, false,
                ApiException.Recovery.SCOPE_NOT_AUTHORIZED);
    }

    private static String titleFor(ApiException e) {
        switch (e.recovery) {
            case USAGE_LIMIT:
                return "Usage limit reached";
            case NOT_ELIGIBLE:
                return "会员额度不可用";
            case RETRY_LATER:
                return e.network ? "网络连接失败" : "服务暂时不可用";
            case FIX_REQUEST:
                return "请求不被支持";
            case ROUTE_UNSUPPORTED:
                return "接口路由不受支持";
            case SCOPE_NOT_AUTHORIZED:
                return "会员额度未授权";
            case REAUTH:
                return "需要重新登录";
            case POLICY_RESTRICTED:
                return "访问受限";
            default:
                return "请求失败";
        }
    }

    private void finish(Callback callback, Models.ChatOutcome outcome) {
        mainHandler.post(() -> {
            streaming = false;
            currentCancel = null;
            activeConversation = null;
            activeAssistant = null;
            callback.onFinished(outcome);
        });
    }
}
