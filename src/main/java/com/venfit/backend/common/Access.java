package com.venfit.backend.common;

import java.util.UUID;
import java.util.function.Supplier;

/** 로그인한 직원, 고객사, ERP용 토큰. */
public interface Access {

    CurrentUser currentUser();

    /**
     * 연결을 오래 열어 두는 요청이 다른 스레드에서 부른다. 부를 때마다 이 로그인의 지금 권한을 새로 확인하며, 끝났으면 AUTH_REQUIRED. 사용자의 활동으로 세지
     * 않는다.
     */
    Supplier<CurrentUser> liveUser();

    UUID tenantId();

    /**
     * 로그인한 직원의 ERP용 토큰. write면 erp.write가 들어 있음을 확인한 토큰이다. 로그인이 없으면 AUTH_REQUIRED, 권한이 없으면
     * ERP_FORBIDDEN.
     */
    String erpToken(boolean write);

    /** 사람이 없는 조회 작업용. 쓰기에는 쓸 수 없다. */
    String erpReadToken();

    /** 도구 요청의 조회용. 자동 작업이면 조회 전용 계정, 직원이 시작한 실행이면 그 직원의 토큰이다. 직원의 로그인이 끝났으면 AUTH_REQUIRED. */
    String erpToken(ToolRun run);

    /** ERP가 401로 거절한 토큰과 같은 종류를 새로 받는다. 직원 토큰을 조회 작업용으로 바꾸지 않는다. */
    String renewErpToken(String refused);
}
