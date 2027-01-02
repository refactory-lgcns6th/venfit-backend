package com.venfit.backend.common;

import com.venfit.backend.common.CurrentUser.Role;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 이 도구를 부를 수 있는 에이전트(API 명세 '에이전트 도구 API'의 호출 에이전트). 적지 않은 도구는 아무도 부를 수 없다. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ToolCallers {

    Agent[] value();

    /**
     * 실행을 시작한 직원에게 필요한 역할. BUYER면 담당 품목행(X-Pr-Line-Id)이 반드시 있어야 하고(lineOptional은 예외), REQUESTER면
     * 요청자 채팅에서만 쓰며 대상이 없어도 된다.
     */
    Role role() default Role.BUYER;

    /** 품목행 없는 구매 담당자 채팅에서도 쓰는 도구인지. 구매 담당자 채팅에서만 쓸 수 있고, 품목행이 있으면 담당인지 확인한다. */
    boolean lineOptional() default false;

    /**
     * 모델을 부르는 모든 실행이 쓰는 도구인지(T-24, T-33). 역할은 실행을 시작한 채팅을 따르고(채팅이 아니면 구매 담당자), 채팅에서는 품목행이 없어도 된다.
     */
    boolean everyRun() default false;

    /** SYSTEM이 시작한 자동 작업(task_run.task) 중 이 도구를 쓸 수 있는 것. 적지 않으면 자동 작업은 이 도구를 쓸 수 없다. */
    String[] systemTasks() default {};

    /** 끝난 실행도 부를 수 있는지. 종료 알림(T-34)의 재전송과 진행 중이던 모델 호출의 결과(T-33)에만 쓰고, 상태는 도구가 확인한다. */
    boolean endedRuns() default false;

    /** X-Agent-Id의 값은 소문자다. 앞의 일곱은 venfit-agent의 roles.py와 같다. */
    enum Agent {
        REQUESTER,
        BUYER,
        INTAKE,
        RECOMMENDATION,
        METADATA,
        QUOTATION,
        NEGOTIATION,
        /** ERP 전송 워크플로 */
        HANDOFF,
        /** 이벤트 처리기 */
        EVENT
    }
}
