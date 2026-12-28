package com.venfit.backend.auth;

/** 도구 API를 부른 쪽이 에이전트 서비스인지. 확인할 수 없으면 POLICY_UNAVAILABLE을 던진다. */
interface ToolCaller {

    boolean isAgent(String token);
}
