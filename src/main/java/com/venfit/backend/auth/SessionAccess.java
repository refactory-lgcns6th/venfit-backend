package com.venfit.backend.auth;

import com.nimbusds.jwt.JWTParser;
import com.venfit.backend.auth.LoginSessions.Session;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import java.text.ParseException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/** ERP용 토큰은 같은 요청 안에서만 다시 쓰고, 다른 요청과 나누거나 저장하지 않는다. */
@Component
class SessionAccess implements Access {

    private static final String READ_ONLY = "READ_ONLY";

    private final UUID tenantId;

    private final LoginSessions sessions;

    private final Idp idp;

    private final LiveLogins logins;

    SessionAccess(
            @Value("${venfit.tenant-id}") UUID tenantId,
            LoginSessions sessions,
            Idp idp,
            LiveLogins logins) {
        this.tenantId = tenantId;
        this.sessions = sessions;
        this.idp = idp;
        this.logins = logins;
    }

    @Override
    public CurrentUser currentUser() {
        return login().user();
    }

    @Override
    public Supplier<CurrentUser> liveUser() {
        String id = login().sessionId();
        return () -> {
            var user =
                    logins.login(id, sessions.find(id).orElseThrow(SessionAccess::required)).user();
            // 로그인 서버가 답하는 동안 로그아웃했을 수 있다
            sessions.find(id).orElseThrow(SessionAccess::required);
            return user;
        };
    }

    @Override
    public UUID tenantId() {
        return tenantId;
    }

    @Override
    public String erpToken(boolean write) {
        Login login = login();
        return once(kind(login, write), () -> exchange(login, write));
    }

    private String exchange(Login login, boolean write) {
        String token = login.tokens().access();
        // 요청을 처리하는 동안 로그인 토큰(5분)이 만료됐으면 갱신한다
        if (idp.verify(token).isEmpty()) {
            return idp.erpToken(renewLogin(login.sessionId(), token), write);
        }
        try {
            return idp.erpToken(token, write);
        } catch (ApiException e) {
            if (e.code() != ErrorCode.AUTH_REQUIRED) {
                throw e;
            }
            // 시계 차이로 로그인 서버만 만료로 봤을 수 있다. 정말 끝난 로그인이면 갱신도 거절된다
            return idp.erpToken(renewLogin(login.sessionId(), token), write);
        }
    }

    @Override
    public String erpReadToken() {
        return once(READ_ONLY, idp::erpReadToken);
    }

    @Override
    public String erpToken(ToolRun run) {
        return run.automatic()
                ? erpReadToken()
                : once(kind(run.actor()), () -> logins.erpToken(run.actor()));
    }

    @Override
    public String renewErpToken(String refused) {
        try {
            // 우리가 방금 받아 쓴 토큰이라 서명은 다시 보지 않고 종류만 읽는다
            var claims = JWTParser.parse(refused).getJWTClaimsSet();
            if (!idp.registration().getClientId().equals(claims.getStringClaim("azp"))) {
                return again(READ_ONLY, idp::erpReadToken);
            }
            // 도구 요청에는 화면 로그인이 없으므로 거절된 토큰의 직원으로 다시 받는다
            Optional<Login> login = current();
            if (login.isPresent()) {
                boolean write = Idp.canWrite(claims.getStringClaim("scope"));
                return again(kind(login.get(), write), () -> exchange(login.get(), write));
            }
            String empNo = claims.getStringClaim("empNo");
            return again(kind(empNo), () -> logins.erpToken(empNo));
        } catch (ParseException e) {
            throw new IllegalArgumentException("ERP용 토큰이 아닙니다."); // 토큰이 로그에 남지 않게 원인을 붙이지 않는다
        }
    }

    private static String kind(Login login, boolean write) {
        return "LOGIN/" + login.sessionId() + "/" + write;
    }

    private static String kind(String empNo) {
        return "RUN/" + empNo;
    }

    /** 이 요청에서 이미 받은 같은 종류의 토큰이 있으면 그것을 쓴다. 요청 밖(배경 작업)에서는 매번 새로 받는다. */
    private static String once(String kind, Supplier<String> issue) {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        return request != null
                        && request.getAttribute(name(kind), RequestAttributes.SCOPE_REQUEST)
                                instanceof String token
                ? token
                : again(kind, issue);
    }

    /** 새로 받지 못해도 거절된 토큰을 다시 쓰지 않게 먼저 지운다. */
    private static String again(String kind, Supplier<String> issue) {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request == null) {
            return issue.get();
        }
        request.removeAttribute(name(kind), RequestAttributes.SCOPE_REQUEST);
        String token = issue.get();
        request.setAttribute(name(kind), token, RequestAttributes.SCOPE_REQUEST);
        return token;
    }

    private static String name(String kind) {
        return SessionAccess.class.getName() + "/" + kind;
    }

    /** 다른 요청이 이미 갱신했으면 그 토큰을 쓴다. */
    private String renewLogin(String sessionId, String old) {
        Session session = sessions.find(sessionId).orElseThrow(SessionAccess::required);
        if (old.equals(session.tokens().access())) {
            session =
                    sessions.renew(sessionId, session, idp::refresh)
                            .orElseThrow(SessionAccess::required);
        }
        return session.tokens().access();
    }

    private static Login login() {
        return current().orElseThrow(SessionAccess::required);
    }

    private static Optional<Login> current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof Login login
                ? Optional.of(login)
                : Optional.empty();
    }

    private static ApiException required() {
        return new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 필요합니다.");
    }
}
