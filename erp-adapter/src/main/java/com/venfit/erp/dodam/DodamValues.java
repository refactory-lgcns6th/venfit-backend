package com.venfit.erp.dodam;

import com.venfit.erp.ApiException;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.springframework.web.client.HttpStatusCodeException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class DodamValues {

    private DodamValues() {}

    static String bearer(String token) {
        if (token == null || token.isBlank()) {
            throw ApiException.authRequired();
        }
        return "Bearer " + token;
    }

    static String text(Map<?, ?> row, String field) {
        String value = nullableText(row, field);
        if (value != null && !value.isBlank()) {
            return value;
        }
        throw ApiException.unavailable();
    }

    static String nullableText(Map<?, ?> row, String field) {
        Object value = row.get(field);
        if (value == null || value instanceof String) {
            return (String) value;
        }
        throw ApiException.unavailable();
    }

    static long wholeNumber(Map<?, ?> row, String field) {
        Object value = row.get(field);
        if (value instanceof Integer n) {
            return n;
        }
        if (value instanceof Long n) {
            return n;
        }
        throw ApiException.unavailable();
    }

    static Long nullableWholeNumber(Map<?, ?> row, String field) {
        Object value = row.get(field);
        if (value == null) {
            return null;
        }
        return wholeNumber(row, field);
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isString() && !value.stringValue().isBlank()) {
            return value.stringValue();
        }
        throw ApiException.unavailable();
    }

    static String nullableText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (value.isString()) {
            return value.stringValue();
        }
        throw ApiException.unavailable();
    }

    static long wholeNumber(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isIntegralNumber() && value.canConvertToLong()) {
            return value.longValue();
        }
        throw ApiException.unavailable();
    }

    /** 규격의 수량은 소수 3자리 문자열이다("2.000"). */
    static String qtyFromMilli(long milli) {
        return BigDecimal.valueOf(milli, 3).toPlainString();
    }

    static String scaledFromKrwMinor(long minor) {
        return BigDecimal.valueOf(minor).setScale(2).toPlainString();
    }

    static long toMilli(JsonNode value, long max) {
        BigDecimal amount = parseDecimal(value, 3);
        if (amount.signum() <= 0) {
            throw ApiException.validation();
        }
        try {
            long milli = amount.movePointRight(3).longValueExact();
            if (milli < 1 || milli > max) {
                throw ApiException.validation();
            }
            return milli;
        } catch (ArithmeticException e) {
            throw ApiException.validation();
        }
    }

    static long toKrwMinor(JsonNode value, long max) {
        BigDecimal amount = parseDecimal(value, 0);
        try {
            long minor = amount.longValueExact();
            if (minor < 0 || minor > max) {
                throw ApiException.validation();
            }
            return minor;
        } catch (ArithmeticException e) {
            throw ApiException.validation();
        }
    }

    private static BigDecimal parseDecimal(JsonNode value, int maxScale) {
        if (value == null || !value.isString()) {
            throw ApiException.validation();
        }
        String text = value.stringValue();
        if (text.length() > 32 || !text.matches("[0-9]+(?:\\.[0-9]+)?")) {
            throw ApiException.validation();
        }
        BigDecimal amount = new BigDecimal(text).stripTrailingZeros();
        if (amount.scale() > maxScale) {
            throw ApiException.validation();
        }
        return amount;
    }

    static LocalDate date(String value) {
        try {
            if (value.length() >= 10
                    && value.substring(0, 10).matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                if (value.length() == 10) {
                    return LocalDate.parse(value);
                }
                String iso = value.replace(' ', 'T');
                if (iso.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+")) {
                    return LocalDateTime.parse(iso).toLocalDate();
                }
                return OffsetDateTime.parse(iso).toLocalDate();
            }
        } catch (DateTimeException e) {
            throw ApiException.unavailable();
        }
        throw ApiException.unavailable();
    }

    static Instant instant(String value) {
        return instant(value, ZoneOffset.UTC);
    }

    static Instant instant(String value, ZoneId zone) {
        String iso = value.replace(' ', 'T');
        try {
            if (iso.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+")) {
                return LocalDateTime.parse(iso).atZone(zone).toInstant();
            }
            return OffsetDateTime.parse(iso).toInstant();
        } catch (DateTimeException e) {
            throw ApiException.unavailable();
        }
    }

    static JsonNode errorBody(ObjectMapper json, HttpStatusCodeException response) {
        try {
            return json.readTree(response.getResponseBodyAsByteArray()).path("error");
        } catch (JacksonException e) {
            throw ApiException.unavailable();
        }
    }
}
