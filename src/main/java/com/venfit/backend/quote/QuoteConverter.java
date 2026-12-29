package com.venfit.backend.quote;

import java.util.Optional;

/** 견적서 PDF를 Markdown으로 바꾸는 이음매. */
public interface QuoteConverter {

    /** 읽을 수 없는 PDF면 비어 있다. 잠시 부르지 못한 것이면 예외를 던져 다시 시도하게 한다. */
    Optional<String> convert(byte[] pdf);
}
