package com.venfit.backend.quote;

import java.util.Optional;

/** 견적서 PDF를 Markdown으로 바꾸는 이음매. */
public interface QuoteConverter {

    /** 읽을 수 없는 PDF면 비어 있다. 외부 호출 실패는 QuoteCallException으로 재시도 여부를 구분한다. */
    Optional<String> convert(byte[] pdf);
}
