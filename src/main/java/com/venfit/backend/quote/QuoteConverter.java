package com.venfit.backend.quote;

import java.util.Optional;

/** 견적서 PDF를 Markdown으로 바꾸는 이음매. */
public interface QuoteConverter {

    /** 안내 문구는 작업 결과에만 저장하고 예외 메시지에는 넣지 않는다. */
    final class UnreadablePdf extends RuntimeException {
        final String notice;

        public UnreadablePdf(String notice) {
            this.notice = notice;
        }
    }

    /**
     * 승인된 안내 문구가 있으면 UnreadablePdf, 그 밖의 읽을 수 없는 PDF면 빈 값. 외부 호출 실패는 QuoteCallException으로 재시도 여부를
     * 구분한다.
     */
    Optional<String> convert(byte[] pdf);
}
