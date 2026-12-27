package com.venfit.backend.quote;

/** 견적 원문(메일 본문·변환 마크다운)에서 항목 값과 원문 조각을 추출하는 이음매. */
public interface QuoteExtractor {

    Extracted extract(String mailBody, String markdown);

    record Extracted(Fields mail, Fields pdf) {
        public static Extracted mailOnly(Fields mail) {
            return new Extracted(mail, null);
        }
    }

    record Field(String value, String snippet, String location) {}

    record Fields(
            Field vendorQuoteNo,
            Field rawItemText,
            Boolean itemMatched,
            String itemMatchReason,
            Field quotedQty,
            Field uom,
            Field finalAmount,
            Field unitPrice,
            Field deliveryDate,
            Field leadTimeDays,
            Field leadTimeBasis,
            Field deliveryRaw,
            Field moq,
            Field priceTerms,
            Field paymentTerms,
            Field validUntil) {}
}
