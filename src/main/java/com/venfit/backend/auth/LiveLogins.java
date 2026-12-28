package com.venfit.backend.auth;

import com.venfit.backend.auth.LoginSessions.Active;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/** 화면 요청 없이 직원의 지금 권한을 본다. 에이전트의 일은 직원의 활동이 아니므로 세션을 연장하지 않는다. */
@Component
class LiveLogins {

    private final LoginSessions sessions;

    private final Idp idp;

    LiveLogins(LoginSessions sessions, Idp idp) {
        this.sessions = sessions;
        this.idp = idp;
    }

    /** 살아 있는 로그인이 없으면 AUTH_REQUIRED. */
    Set<Role> roles(String empNo) {
        return withLogin(empNo, SessionFilter::roles);
    }

    /** 그 직원의 조회용 ERP 토큰. 살아 있는 로그인이 없으면 AUTH_REQUIRED. */
    String erpToken(String empNo) {
        return withLogin(empNo, login -> idp.erpToken(login.getTokenValue(), false));
    }

    private <T> T withLogin(String empNo, Function<Jwt, T> use) {
        for (Active login : sessions.active(empNo)) {
            // 만료됐거나 로그인 서버만 만료로 봤으면 갱신한 토큰으로 한 번 더 본다
            for (boolean renew : new boolean[] {false, true}) {
                Jwt token =
                        (renew
                                        ? sessions.renew(
                                                login.hash(), login.session(), idp::refresh)
                                        : Optional.of(login.session()))
                                .flatMap(session -> idp.verify(session.tokens().access()))
                                .orElse(null);
                if (token == null || !empNo.equals(token.getClaimAsString("empNo"))) {
                    continue;
                }
                try {
                    return use.apply(token);
                } catch (ApiException e) {
                    if (e.code() != ErrorCode.AUTH_REQUIRED) {
                        throw e;
                    }
                }
            }
        }
        throw new ApiException(ErrorCode.AUTH_REQUIRED, "작업을 시작한 직원의 로그인이 끝났습니다.");
    }
}
