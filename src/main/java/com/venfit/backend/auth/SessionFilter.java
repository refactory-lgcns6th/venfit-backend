package com.venfit.backend.auth;

import com.venfit.backend.auth.LoginSessions.Session;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** 세션 쿠키로 로그인을 확인한다. 권한은 세션에 적어 두지 않고 요청마다 토큰에서 읽는다. */
class SessionFilter extends OncePerRequestFilter {

    private final LoginSessions sessions;

    private final Idp idp;

    private final HandlerExceptionResolver errors;

    SessionFilter(LoginSessions sessions, Idp idp, HandlerExceptionResolver errors) {
        this.sessions = sessions;
        this.idp = idp;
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
                sessions.touch(id)
                        .ifPresent(session -> {
                            // 로그인 서버가 꺼져 있어도 로그아웃은 되어야 하므로 토큰을 확인하지 않는다
                            Login login =
                                    request.getRequestURI().equals(LoginController.LOGOUT)
                                            ? new Login(
                                                    id,
                                                    new CurrentUser(session.empNo(), Set.of()),
                                                    session.empNo(),
                                                    session.tokens())
                                            : login(id, session);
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

    private Login login(String id, Session session) {
        Jwt token = idp.verifyLive(session.tokens()).orElse(null);
        if (token == null) {
            // 관리자가 철회한 로그인이면 갱신도 거절된다
            session = sessions.renew(id, session, idp::refresh).orElseThrow(SessionFilter::ended);
            // 갱신이 거절돼도 다른 요청이 철회 직전에 받아 둔 토큰이 올 수 있어 다시 묻는다
            token = idp.verifyLive(session.tokens()).orElseThrow(SessionFilter::ended);
        }
        if (!session.empNo().equals(token.getClaimAsString("empNo"))) {
            throw ended();
        }
        String name = token.getClaimAsString("name");
        return new Login(
                id,
                new CurrentUser(session.empNo(), roles(token)),
                name == null ? session.empNo() : name,
                session.tokens());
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

    private static ApiException ended() {
        return new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 끝났습니다. 다시 로그인해 주세요.");
    }
}
