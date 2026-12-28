package com.venfit.backend.common;

import java.util.UUID;

/** 도구를 부른 실행. 컨트롤러가 @RequestAttribute(ToolRun.NAME)으로 받는다. actor는 실행을 시작한 직원의 사번이다. */
public record ToolRun(UUID taskRunId, String task, String actor) {

    public static final String NAME = "toolRun";
}
