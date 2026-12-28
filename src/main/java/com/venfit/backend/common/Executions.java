package com.venfit.backend.common;

import java.util.Map;
import java.util.UUID;

/** 외부 쓰기 실행 이력(SYS-03·04). 부른 쪽의 트랜잭션에 들어간다. 외부 호출은 커밋한 뒤에 한다. */
public interface Executions {

    /** 같은 키·같은 내용이면 기존 실행(created=false), 같은 키·다른 내용이면 IDEMPOTENCY_CONFLICT. */
    ExecutionResult start(ExecutionCommand command);

    /** 이미 끝난(SUCCEEDED·REJECTED) 실행은 바꾸지 않고 그대로 돌려준다. */
    ExecutionResult finish(
            UUID executionId,
            ExecutionStatus status,
            String externalRef,
            Map<String, Object> result);

    /** 끝난 실행도 바꾼다. 담당자가 먼저 확정한 결과까지 외부의 답으로 다시 정할 때 쓰고, 그 밖에는 finish를 쓴다. */
    ExecutionResult correct(
            UUID executionId,
            ExecutionStatus status,
            String externalRef,
            Map<String, Object> result);

    enum ExecutionAction {
        ERP_PR_CREATE,
        MAIL_SEND,
        ERP_QUOTE_TRANSFER
    }

    enum ExecutionTargetType {
        PURCHASE_REQUEST,
        DRAFT_VERSION
    }

    enum ExecutionStatus {
        STARTED,
        SUCCEEDED,
        FAILED,
        UNKNOWN,
        REJECTED,
        NOT_PROCESSED
    }

    record ExecutionCommand(
            ExecutionAction action,
            ExecutionTargetType targetType,
            UUID targetId,
            String requestKey,
            String payloadHash,
            UUID approvalId,
            String actor) {}

    record ExecutionResult(
            UUID executionId, ExecutionStatus status, String externalRef, boolean created) {}
}
