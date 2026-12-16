package org.imtp.api.config.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.imtp.api.domain.entity.TokenInfo;
import org.imtp.common.enums.ClientType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.util.StringUtils;

import java.time.Duration;

/**
 * Web 端 HttpOnly Cookie 认证读写工具类
 */
public final class AuthCookieUtils {

    public static final String ACCESS_TOKEN_COOKIE = "accessToken";
    public static final String ACCESS_TOKEN_COOKIE_ALT = "access_token";
    public static final String REFRESH_TOKEN_COOKIE = "refreshToken";
    public static final String REFRESH_TOKEN_PATH = "/refreshToken";

    private AuthCookieUtils() {
    }

    public static String extractAccessToken(HttpServletRequest request) {
        return extractCookie(request, ACCESS_TOKEN_COOKIE, ACCESS_TOKEN_COOKIE_ALT);
    }

    public static String extractRefreshToken(HttpServletRequest request) {
        return extractCookie(request, REFRESH_TOKEN_COOKIE);
    }

    public static String extractCookie(HttpServletRequest request, String... names) {
        if (request == null || names == null || names.length == 0) {
            return null;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return null;
        }
        for (Cookie cookie : cookies) {
            for (String name : names) {
                if (name.equalsIgnoreCase(cookie.getName()) && StringUtils.hasText(cookie.getValue())) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }

    /**
     * Web 端写入 HttpOnly Cookie 并返回脱敏后的 TokenInfo（不包含明文 token）；
     * 非 Web 端原样返回 TokenInfo。
     */
    public static TokenInfo applyWebAuthCookiesIfNeeded(
            HttpServletResponse response,
            TokenInfo tokenInfo,
            SecurityProperties securityProperties) {
        if (tokenInfo == null || tokenInfo.getClientType() != ClientType.WEB) {
            return tokenInfo;
        }
        writeAuthCookies(response, tokenInfo, securityProperties);
        return TokenInfo.builder()
                .id(tokenInfo.getId())
                .userId(tokenInfo.getUserId())
                .clientType(tokenInfo.getClientType())
                .expiration(tokenInfo.getExpiration())
                .build();
    }

    public static void writeAuthCookies(
            HttpServletResponse response,
            TokenInfo tokenInfo,
            SecurityProperties securityProperties) {
        SecurityProperties.CookieConfig cookieConfig = securityProperties.getCookie();
        long accessMaxAge = securityProperties.getJwt().getExpiration();
        long refreshMaxAge = securityProperties.getJwt().getRefreshExpiration();

        if (StringUtils.hasText(tokenInfo.getAccessToken())) {
            ResponseCookie accessCookie = buildCookie(
                    ACCESS_TOKEN_COOKIE,
                    tokenInfo.getAccessToken(),
                    "/",
                    Duration.ofSeconds(accessMaxAge),
                    cookieConfig
            );
            response.addHeader(HttpHeaders.SET_COOKIE, accessCookie.toString());
        }
        if (StringUtils.hasText(tokenInfo.getRefreshToken())) {
            ResponseCookie refreshCookie = buildCookie(
                    REFRESH_TOKEN_COOKIE,
                    tokenInfo.getRefreshToken(),
                    REFRESH_TOKEN_PATH,
                    Duration.ofSeconds(refreshMaxAge),
                    cookieConfig
            );
            response.addHeader(HttpHeaders.SET_COOKIE, refreshCookie.toString());
        }
    }

    public static void clearAuthCookies(
            HttpServletResponse response,
            SecurityProperties securityProperties) {
        SecurityProperties.CookieConfig cookieConfig = securityProperties.getCookie();
        ResponseCookie clearAccess = buildCookie(ACCESS_TOKEN_COOKIE, "", "/", Duration.ZERO, cookieConfig);
        ResponseCookie clearRefresh = buildCookie(REFRESH_TOKEN_COOKIE, "", REFRESH_TOKEN_PATH, Duration.ZERO, cookieConfig);
        response.addHeader(HttpHeaders.SET_COOKIE, clearAccess.toString());
        response.addHeader(HttpHeaders.SET_COOKIE, clearRefresh.toString());
    }

    private static ResponseCookie buildCookie(
            String name,
            String value,
            String path,
            Duration maxAge,
            SecurityProperties.CookieConfig cookieConfig) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(cookieConfig.isSecure())
                .path(path)
                .maxAge(maxAge)
                .sameSite(cookieConfig.getSameSite());
        if (StringUtils.hasText(cookieConfig.getDomain())) {
            builder.domain(cookieConfig.getDomain());
        }
        return builder.build();
    }
}
