package com.venfit.backend.common;

import java.util.UUID;

/** 도구를 부른 실행. 컨트롤러가 @RequestAttribute(ToolRun.NAME)으로 받는다. actor는 실행을 시작한 직원의 사번이다. */
public record ToolRun(UUID taskRunId, String task, String actor) {

    public static final String NAME = "toolRun";
    public static final String LINE_ID = "toolRunLineId";

    /** 직원이 아니라 백엔드가 시작한 자동 작업인지. */
    public boolean automatic() {
        return "SYSTEM".equals(actor);
    }
}
