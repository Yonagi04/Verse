package com.yonagi.verse.common.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

/**
 * JWT 工具类 — 生成、解析、验证 Token
 *
 * @author Yonagi
 */
@Slf4j
@Component
public class JwtUtil {

    private static final int MIN_SECRET_BYTES = 32;

    private final SecretKey secretKey;
    private final long expiration;

    public JwtUtil(@Value("${verse.security.jwt.secret}") String secret,
                   @Value("${verse.security.jwt.expiration}") long expiration) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("verse.security.jwt.secret must not be blank");
        }
        if (!secret.equals(secret.trim())) {
            throw new IllegalArgumentException(
                    "verse.security.jwt.secret must not contain leading or trailing whitespace");
        }
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException(
                    "verse.security.jwt.secret must be at least " + MIN_SECRET_BYTES
                            + " UTF-8 bytes, got " + keyBytes.length);
        }
        this.secretKey = Keys.hmacShaKeyFor(keyBytes);
        this.expiration = expiration;
    }

    /**
     * 生成 JWT Token
     *
     * @param userId   业务 user_id
     * @param username 用户名
     * @return JWT 字符串
     */
    public String generateToken(Long userId, String username) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expiration);

        return Jwts.builder()
                .subject(String.valueOf(userId))
                .id(java.util.UUID.randomUUID().toString())
                .claim("username", username)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(secretKey)
                .compact();
    }

    /**
     * 生成重置密码的 JWT Token
     * @param phone
     * @param code
     * @return
     */
    public String generateResetPasswordToken(String phone, String code) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expiration);

        return Jwts.builder()
                .subject(phone)
                .id(java.util.UUID.randomUUID().toString())
                .claim("code", code)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(secretKey)
                .compact();
    }

    public String generateCloseTenantToken(Long tenantId, Long userId, Long expiration) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expiration);

        return Jwts.builder()
                .subject(String.valueOf(tenantId))
                .claim("userId", userId)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(secretKey)
                .compact();
    }

    public String generateRemoveLlmToken(Long serviceId, Long tenantId, Long expiration) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expiration);

        return Jwts.builder()
                .subject(String.valueOf(tenantId))
                .claim("serviceId", serviceId)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(secretKey)
                .compact();
    }

    /**
     * 解析 Token，返回 Claims
     *
     * @param token JWT 字符串
     * @return Claims
     * @throws ExpiredJwtException Token 已过期
     * @throws JwtException       Token 格式或签名无效
     */
    public Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(secretKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    /**
     * 验证 Token 是否有效（签名正确 + 未过期）
     *
     * @param token JWT 字符串
     * @return true=有效, false=无效
     */
    public boolean validateToken(String token) {
        try {
            parseToken(token);
            return true;
        } catch (ExpiredJwtException e) {
            log.debug("Token 已过期: {}", e.getMessage());
            return false;
        } catch (JwtException e) {
            log.debug("Token 无效: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 判断 Token 是否已过期（返回 true 表示过期）
     */
    public boolean isTokenExpired(String token) {
        try {
            parseToken(token);
            return false;
        } catch (ExpiredJwtException e) {
            return true;
        } catch (JwtException e) {
            return false;
        }
    }
}
