package com.venfit.backend.common;

import java.util.List;
import java.util.UUID;

/** 담당자의 보류로 멈추고 재개로 이어 가는 에이전트 실행. purchaseRequestLineId가 없으면 구매요청 전체다. */
public interface HeldRuns {

    /** 진행 중인 실행을 멈춘 것으로 바꾸고 그 실행들을 돌려준다. 부른 쪽의 트랜잭션에 들어간다. */
    List<UUID> hold(UUID purchaseRequestId, UUID purchaseRequestLineId);

    /** 보류로 멈춘 실행 중 더는 보류가 아닌 것을 다시 대기시킨다. 부른 쪽의 트랜잭션에 들어간다. */
    void resume(UUID purchaseRequestId, UUID purchaseRequestLineId);

    /** 에이전트에 멈춤을 알린다. 커밋한 뒤에 부르고, 실패해도 예외를 내지 않는다. */
    void notifyHeld(List<UUID> taskRunIds);
}
