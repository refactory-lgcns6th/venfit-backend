package com.venfit.backend.quote;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** 시험 전용 이음매 구현: 회신 본문 저장소와 공동 시험 회신 형식 파서. */
@TestConfiguration
public class TestQuoteSupport {

    public static final Map<UUID, String> MAIL_BODIES = new ConcurrentHashMap<>();
    public static volatile BiFunction<String, String, QuoteExtractor.Extracted> overrideExtractor;
    public static volatile QuoteExtractor overrideRequestExtractor;

    public static void reset() {
        MAIL_BODIES.clear();
        overrideExtractor = null;
        overrideRequestExtractor = null;
    }

    @Bean
    @Primary
    MailTexts testMailTexts() {
        return MAIL_BODIES::get;
    }

    @Bean
    @Primary
    QuoteExtractor testQuoteExtractor() {
        return (request, traceId) -> {
            QuoteExtractor requestCustom = overrideRequestExtractor;
            if (requestCustom != null) {
                return requestCustom.extract(request, traceId);
            }
            BiFunction<String, String, QuoteExtractor.Extracted> custom = overrideExtractor;
            if (custom != null) {
                return custom.apply(request.mailBody(), request.markdown());
            }
            return new QuoteExtractor.Extracted(
                    parse(request.mailBody(), "mail"), parse(request.markdown(), "pdf"));
        };
    }

    public static QuoteExtractor.Fields parse(String text, String prefix) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String[] lines = text.split("\\R");
        QuoteExtractor.Field quoteNo = null;
        QuoteExtractor.Field rawItem = null;
        QuoteExtractor.Field qty = null;
        QuoteExtractor.Field uom = null;
        QuoteExtractor.Field unitPrice = null;
        QuoteExtractor.Field finalAmount = null;
        QuoteExtractor.Field deliveryDate = null;
        QuoteExtractor.Field leadDays = null;
        QuoteExtractor.Field leadBasis = null;
        QuoteExtractor.Field deliveryRaw = null;
        QuoteExtractor.Field moq = null;
        QuoteExtractor.Field priceTerms = null;
        QuoteExtractor.Field paymentTerms = null;
        QuoteExtractor.Field validUntil = null;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            String loc = prefix + ":L" + (i + 1);
            if (line.startsWith("견적번호:")) {
                quoteNo = new QuoteExtractor.Field(afterColon(line), line, loc);
            } else if (line.startsWith("품목:")) {
                rawItem = new QuoteExtractor.Field(afterColon(line), line, loc);
            } else if (line.startsWith("수량:")) {
                String v = afterColon(line);
                Matcher m =
                        Pattern.compile("(\\d+(?:,\\d{3})*(?:\\.\\d+)?)\\s*([A-Za-z가-힣]+)")
                                .matcher(v);
                if (m.find()) {
                    qty = new QuoteExtractor.Field(m.group(1).replace(",", ""), line, loc);
                    uom = new QuoteExtractor.Field(m.group(2), line, loc);
                }
            } else if (line.startsWith("단가:")) {
                String num = firstNumber(afterColon(line));
                if (num != null) {
                    unitPrice = new QuoteExtractor.Field(num, line, loc);
                }
            } else if (line.startsWith("합계:")) {
                String v = afterColon(line);
                String num = firstNumber(v);
                if (num != null) {
                    finalAmount = new QuoteExtractor.Field(num, line, loc);
                }
                Matcher terms = Pattern.compile("\\(([^)]+)\\)").matcher(v);
                if (terms.find()) {
                    priceTerms = new QuoteExtractor.Field(terms.group(1).trim(), line, loc);
                }
            } else if (line.startsWith("납기:")) {
                String v = afterColon(line);
                deliveryRaw = new QuoteExtractor.Field(v, line, loc);
                Matcher dateM = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})").matcher(v);
                if (dateM.find()) {
                    deliveryDate = new QuoteExtractor.Field(dateM.group(1), line, loc);
                } else {
                    Matcher dayM = Pattern.compile("(\\d+)\\s*일").matcher(v);
                    if (dayM.find()) {
                        leadDays = new QuoteExtractor.Field(dayM.group(1), line, loc);
                    }
                    String basis =
                            v.contains("영업일")
                                    ? "BUSINESS_DAYS"
                                    : v.contains("달력일") ? "CALENDAR_DAYS" : "UNKNOWN";
                    leadBasis = new QuoteExtractor.Field(basis, line, loc);
                }
            } else if (line.startsWith("MOQ:") || line.startsWith("최소주문수량:")) {
                String num = firstNumber(afterColon(line));
                if (num != null) {
                    moq = new QuoteExtractor.Field(num, line, loc);
                }
            } else if (line.startsWith("결제조건:")) {
                paymentTerms = new QuoteExtractor.Field(afterColon(line), line, loc);
            } else if (line.startsWith("견적 유효기간:") || line.startsWith("유효기간:")) {
                Matcher dateM = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})").matcher(line);
                if (dateM.find()) {
                    validUntil = new QuoteExtractor.Field(dateM.group(1), line, loc);
                }
            }
        }
        return new QuoteExtractor.Fields(
                quoteNo,
                rawItem,
                null,
                null,
                qty,
                uom,
                finalAmount,
                unitPrice,
                deliveryDate,
                leadDays,
                leadBasis,
                deliveryRaw,
                moq,
                priceTerms,
                paymentTerms,
                validUntil);
    }

    private static String afterColon(String line) {
        int idx = line.indexOf(':');
        return idx < 0 ? line.trim() : line.substring(idx + 1).trim();
    }

    private static String firstNumber(String text) {
        Matcher m = Pattern.compile("(\\d+(?:,\\d{3})*(?:\\.\\d+)?)").matcher(text);
        return m.find() ? m.group(1).replace(",", "") : null;
    }
}
