package com.venfit.backend.common;

import java.util.UUID;

/** 요청 본문의 품목행. 입력 오류가 어느 행의 것인지 알리는 데 쓴다. 새 행이면 ID가 null이다. */
public interface LineInput {

    UUID purchaseRequestLineId();
}
