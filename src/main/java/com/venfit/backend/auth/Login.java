package com.venfit.backend.auth;

import com.venfit.backend.auth.LoginSessions.Tokens;
import com.venfit.backend.common.CurrentUser;

/** 요청 하나 동안의 로그인 정보. 로그에 실수로 찍혀도 쿠키 값과 토큰이 나오지 않게 한다. */
record Login(String sessionId, CurrentUser user, String displayName, Tokens tokens) {

    @Override
    public String toString() {
        return "Login[" + user.empNo() + "]";
    }
}
