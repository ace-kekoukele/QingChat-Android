package com.qingchat.app;

/**
 * 固定的官方端点。生产构建只使用 {@link #PRODUCTION}；包内可见的构造器仅用于主机单元测试的本地模拟服务。
 * 不提供任何 API key、backend-api 或第三方客户端 ID 配置入口。
 */
final class Endpoints {
    final String authorizationEndpoint;
    final String tokenEndpoint;
    final String jwksUri;
    final String discoveryUri;
    final String modelsEndpoint;
    final String responsesEndpoint;
    final String revocationFallback;

    static final Endpoints PRODUCTION = new Endpoints(
            "https://auth.openai.com/api/accounts/authorize",
            "https://auth.openai.com/api/accounts/oauth/token",
            "https://auth.openai.com/.well-known/jwks.json",
            "https://auth.openai.com/.well-known/openid-configuration",
            "https://api.openai.com/v1/models",
            "https://api.openai.com/v1/responses",
            "https://auth.openai.com/api/accounts/oauth/revoke"
    );

    Endpoints(String authorizationEndpoint, String tokenEndpoint, String jwksUri, String discoveryUri,
              String modelsEndpoint, String responsesEndpoint, String revocationFallback) {
        this.authorizationEndpoint = authorizationEndpoint;
        this.tokenEndpoint = tokenEndpoint;
        this.jwksUri = jwksUri;
        this.discoveryUri = discoveryUri;
        this.modelsEndpoint = modelsEndpoint;
        this.responsesEndpoint = responsesEndpoint;
        this.revocationFallback = revocationFallback;
    }
}
