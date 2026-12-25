package com.qingchat.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

/**
 * 仅接受 RS256 的 OpenAI ID token：校验 JWKS 签名、iss、aud、exp、iat、nbf、nonce、sub。
 * 不信任 token 头里的任何密钥 URL（jku/x5u），密钥只从官方 JWKS 响应中按 kid 选取。
 */
final class JwtValidator {

    static final long LEEWAY_SEC = 5;

    private JwtValidator() {
    }

    static Models.VerifiedIdentity verifyIdToken(String idToken, String expectedNonce,
                                                 String expectedClientId, String jwksJson,
                                                 long nowSec) throws AuthException {
        if (idToken == null || idToken.isEmpty()) {
            throw new AuthException("ID token 为空", "invalid_id_token");
        }
        if (expectedClientId == null || expectedClientId.isEmpty()) {
            throw new AuthException("缺少用于校验的 client_id", "invalid_id_token");
        }
        if (expectedNonce == null || expectedNonce.isEmpty()) {
            throw new AuthException("缺少用于校验的 nonce", "invalid_id_token");
        }
        String[] parts = idToken.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new AuthException("ID token 格式无效", "invalid_id_token");
        }
        JSONObject header;
        JSONObject claims;
        byte[] signatureBytes;
        try {
            Base64.Decoder decoder = Base64.getUrlDecoder();
            header = new JSONObject(new String(decoder.decode(parts[0]), StandardCharsets.UTF_8));
            claims = new JSONObject(new String(decoder.decode(parts[1]), StandardCharsets.UTF_8));
            signatureBytes = decoder.decode(parts[2]);
        } catch (Exception e) {
            throw new AuthException("ID token 编码无效", "invalid_id_token");
        }

        String alg = header.optString("alg", "");
        String kid = header.optString("kid", "");
        if (!"RS256".equals(alg)) {
            throw new AuthException("ID token 签名算法不受支持", "invalid_id_token_header");
        }
        if (kid.trim().isEmpty()) {
            throw new AuthException("ID token 缺少 kid", "invalid_id_token_header");
        }
        if (header.has("crit")) {
            throw new AuthException("ID token 含不支持的 crit 头", "invalid_id_token_header");
        }

        PublicKey key = findKey(jwksJson, kid);
        if (key == null) {
            throw new AuthException("未找到匹配的 JWKS 签名密钥", "unknown_signing_key");
        }
        boolean validSignature;
        try {
            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initVerify(key);
            sig.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            validSignature = sig.verify(signatureBytes);
        } catch (Exception e) {
            throw new AuthException("ID token 签名校验失败", "invalid_id_token_signature");
        }
        if (!validSignature) {
            throw new AuthException("ID token 签名校验失败", "invalid_id_token_signature");
        }

        String issuer = claims.optString("iss", "");
        if (!OAuthPkce.ISSUER.equals(issuer)) {
            throw new AuthException("ID token issuer 不匹配", "invalid_id_token_issuer");
        }
        String audience = matchAudience(claims.opt("aud"), expectedClientId);
        if (audience == null) {
            throw new AuthException("ID token audience 不匹配", "invalid_id_token_audience");
        }
        String azp = claims.has("azp") ? claims.optString("azp", "") : "";
        if (!azp.isEmpty() && !OAuthPkce.constantTimeEquals(azp, expectedClientId)) {
            throw new AuthException("ID token azp 不匹配", "invalid_id_token_audience");
        }

        Long exp = numberClaim(claims, "exp");
        Long iat = numberClaim(claims, "iat");
        Long nbf = claims.has("nbf") ? numberClaim(claims, "nbf") : null;
        if (exp == null || iat == null || (claims.has("nbf") && nbf == null)) {
            throw new AuthException("ID token 缺少有效的时间声明", "invalid_id_token_time");
        }
        if (nowSec > exp + LEEWAY_SEC) {
            throw new AuthException("ID token 已过期", "id_token_expired");
        }
        if (iat > nowSec + LEEWAY_SEC) {
            throw new AuthException("ID token 签发时间异常", "invalid_id_token_time");
        }
        if (nbf != null && nbf > nowSec + LEEWAY_SEC) {
            throw new AuthException("ID token 尚未生效", "invalid_id_token_time");
        }

        String nonce = claims.optString("nonce", "");
        if (!OAuthPkce.constantTimeEquals(nonce, expectedNonce)) {
            throw new AuthException("ID token nonce 不匹配", "invalid_id_token_nonce");
        }

        String subject = claims.optString("sub", "");
        if (subject.trim().isEmpty()) {
            throw new AuthException("ID token 缺少 subject", "invalid_id_token_subject");
        }
        String sid = "";
        if (claims.has("sid")) {
            sid = claims.optString("sid", "");
            if (sid.trim().isEmpty()) {
                throw new AuthException("ID token 的 sid 无效", "invalid_id_token_subject");
            }
        }
        String email = "";
        if (claims.has("email") && !claims.isNull("email")) {
            Object emailObj = claims.opt("email");
            if (!(emailObj instanceof String)) {
                throw new AuthException("ID token 的 email 无效", "invalid_id_token_claims");
            }
            email = ((String) emailObj).trim();
        }

        Models.VerifiedIdentity identity = new Models.VerifiedIdentity();
        identity.subject = subject;
        identity.email = email;
        identity.issuer = issuer;
        identity.audience = audience;
        identity.expiresAtSec = exp;
        identity.issuedAtSec = iat;
        identity.nonce = nonce;
        identity.sid = sid;
        return identity;
    }

    private static Long numberClaim(JSONObject claims, String name) {
        Object v = claims.opt(name);
        if (!(v instanceof Number)) return null;
        double d = ((Number) v).doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) return null;
        return ((Number) v).longValue();
    }

    private static String matchAudience(Object aud, String expectedClientId) {
        if (aud instanceof String) {
            return OAuthPkce.constantTimeEquals((String) aud, expectedClientId) ? (String) aud : null;
        }
        if (aud instanceof JSONArray) {
            JSONArray arr = (JSONArray) aud;
            for (int i = 0; i < arr.length(); i++) {
                Object item = arr.opt(i);
                if (item instanceof String && OAuthPkce.constantTimeEquals((String) item, expectedClientId)) {
                    return (String) item;
                }
            }
        }
        return null;
    }

    private static PublicKey findKey(String jwksJson, String kid) throws AuthException {
        if (jwksJson == null || jwksJson.isEmpty()) {
            throw new AuthException("JWKS 为空", "jwks_unavailable");
        }
        JSONObject jwks;
        try {
            jwks = new JSONObject(jwksJson);
        } catch (JSONException e) {
            throw new AuthException("JWKS 格式无效", "jwks_unavailable");
        }
        JSONArray keys = jwks.optJSONArray("keys");
        if (keys == null) return null;
        for (int i = 0; i < keys.length(); i++) {
            JSONObject jwk = keys.optJSONObject(i);
            if (jwk == null) continue;
            if (!OAuthPkce.constantTimeEquals(kid, jwk.optString("kid", ""))) continue;
            if (!"RSA".equals(jwk.optString("kty", ""))) continue;
            if (jwk.has("use") && !"sig".equals(jwk.optString("use", ""))) continue;
            if (jwk.has("alg") && !"RS256".equals(jwk.optString("alg", ""))) continue;
            String n = jwk.optString("n", "");
            String e = jwk.optString("e", "");
            if (n.isEmpty() || e.isEmpty()) continue;
            try {
                BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(n));
                BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(e));
                if (modulus.bitLength() < 2048) continue;
                RSAPublicKeySpec spec = new RSAPublicKeySpec(modulus, exponent);
                return KeyFactory.getInstance("RSA").generatePublic(spec);
            } catch (Exception ignored) {
                // 尝试下一个匹配的密钥
            }
        }
        return null;
    }
}
