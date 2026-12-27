package com.venfit.erp.port;

/** 독립 메일 커넥터가 호출자 토큰의 유효성과 쓰기 권한을 확인하는 경계. */
public interface MailTokenAuthorizer {

    void verify(String rawToken, boolean requireWrite);
}
