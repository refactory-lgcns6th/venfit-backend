package com.venfit.backend.auth;

import com.venfit.backend.auth.LoginSessions.Active;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import java.util.Set;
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
        for (Active login : sessions.active(empNo)) {
            Jwt token =
                    idp.verify(login.session().tokens().access())
                            .or(() ->
                                    sessions.renew(login.hash(), login.session(), idp::refresh)
                                            .flatMap(s -> idp.verify(s.tokens().access())))
                            .orElse(null);
            if (token != null && empNo.equals(token.getClaimAsString("empNo"))) {
                return SessionFilter.roles(token);
            }
        }
        throw new ApiException(ErrorCode.AUTH_REQUIRED, "작업을 시작한 직원의 로그인이 끝났습니다.");
    }
}
