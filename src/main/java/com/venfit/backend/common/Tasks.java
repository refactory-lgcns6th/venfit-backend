package com.venfit.backend.common;

import java.util.Map;
import java.util.UUID;

/** 에이전트·배경 작업 등록(task_run). 부른 쪽의 트랜잭션에 들어간다. */
public interface Tasks {

    /** 같은 eventId와 task면 기존 taskRunId를 돌려준다. */
    UUID enqueue(TaskCommand command);

    record TaskCommand(
            String startKind,
            String eventId,
            String task,
            UUID purchaseRequestLineId,
            String actor,
            Map<String, Object> payload) {}
}
