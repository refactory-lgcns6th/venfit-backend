package com.venfit.backend.rfq;

import java.util.UUID;

/** 견적이 든 회신으로 분류를 저장했다(T-31). 분류와 같은 트랜잭션에서 낸다. hasBody는 잠금을 잡기 전에 읽은 결과다. */
public record QuoteReplyClassified(UUID mailMessageId, boolean hasBody) {}
