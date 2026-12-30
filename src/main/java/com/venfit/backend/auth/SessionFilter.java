package com.venfit.backend.auth;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** 세션 쿠키로 로그인을 확인한다. 권한은 세션에 적어 두지 않고 요청마다 토큰에서 읽는다. */
class SessionFilter extends OncePerRequestFilter {

    /** 화면이 켜져 있기만 해도 스스로 부르는 알림 조회. 활동으로 세면 30분 만료가 되지 않는다. */
    private static final RequestMatcher PASSIVE =
            new OrRequestMatcher(
                    PathPatternRequestMatcher.withDefaults()
                            .matcher(HttpMethod.GET, "/api/v1/notifications"),
                    PathPatternRequestMatcher.withDefaults()
                            .matcher(HttpMethod.GET, "/api/v1/notifications/stream"));

    private final LoginSessions sessions;

    private final LiveLogins logins;

    private final HandlerExceptionResolver errors;

    SessionFilter(LoginSessions sessions, LiveLogins logins, HandlerExceptionResolver errors) {
        this.sessions = sessions;
        this.logins = logins;
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !SecurityConfig.API.matches(request)
                || path.equals(LoginController.LOGIN)
                || path.equals(LoginController.CALLBACK);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = Cookies.read(request, Cookies.SESSION);
        try {
            if (id != null) {
                (PASSIVE.matches(request) ? sessions.find(id) : sessions.touch(id))
                        .ifPresent(session -> {
                            // 로그인 서버가 꺼져 있어도 로그아웃은 되어야 하므로 토큰을 확인하지 않는다
                            Login login =
                                    request.getRequestURI().equals(LoginController.LOGOUT)
                                            ? new Login(
                                                    id,
                                                    new CurrentUser(session.empNo(), Set.of()),
                                                    session.empNo(),
                                                    session.tokens())
                                            : logins.login(id, session);
                            SecurityContextHolder.getContext()
                                    .setAuthentication(
                                            UsernamePasswordAuthenticationToken.authenticated(
                                                    login, null, List.of()));
                        });
            }
        } catch (ApiException e) {
            if (e.code() == ErrorCode.AUTH_REQUIRED) {
                sessions.delete(id);
            }
            errors.resolveException(request, response, null, e);
            return;
        }
        chain.doFilter(request, response);
    }

    /** 벤핏의 네 역할만 인정한다. */
    static Set<Role> roles(Jwt token) {
        Map<String, Object> access = token.getClaimAsMap("realm_access");
        return access != null && access.get("roles") instanceof List<?> names
                ? Arrays.stream(Role.values())
                        .filter(r -> names.contains(r.name()))
                        .collect(Collectors.toUnmodifiableSet())
                : Set.of();
    }
}
