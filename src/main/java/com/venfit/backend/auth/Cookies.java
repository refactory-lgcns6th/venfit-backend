package com.venfit.backend.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.util.WebUtils;

/** 자바스크립트가 읽지 못하는 쿠키. HTTPS는 ALB가 맡아 요청만 보고는 알 수 없으므로 Secure는 baseUrl로 정한다. */
@Component
class Cookies {

    static final String SESSION = "VENFIT_SESSION";

    static final String LOGIN = "VENFIT_LOGIN";

    final boolean secure;

    Cookies(AuthProperties properties) {
        this.secure = properties.baseUrl().startsWith("https://");
    }

    static String read(HttpServletRequest request, String name) {
        Cookie cookie = WebUtils.getCookie(request, name);
        return cookie == null || cookie.getValue().isEmpty() ? null : cookie.getValue();
    }

    /** maxAge가 음수면 브라우저를 닫을 때 지워진다. */
    void write(HttpServletResponse response, String name, String value, Duration maxAge) {
        response.addHeader(
                HttpHeaders.SET_COOKIE,
                ResponseCookie.from(name, value)
                        .httpOnly(true)
                        .secure(secure)
                        .sameSite("Lax")
                        .path("/")
                        .maxAge(maxAge)
                        .build()
                        .toString());
    }

    void expire(HttpServletResponse response, String name) {
        write(response, name, "", Duration.ZERO);
    }
}
