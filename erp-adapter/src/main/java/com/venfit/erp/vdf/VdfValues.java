package com.venfit.erp.vdf;

import com.venfit.erp.ApiException;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

final class VdfValues {

    private VdfValues() {}

    static String bearer(String token) {
        if (token == null || token.isBlank()) {
            throw ApiException.authRequired();
        }
        return "Bearer " + token;
    }

    static String equal(String field, String value) {
        return field + " eq '" + value.replace("'", "''") + "'";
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

    static BigDecimal decimal(Map<?, ?> row, String field) {
        try {
            return new BigDecimal(text(row, field));
        } catch (NumberFormatException e) {
            throw ApiException.unavailable();
        }
    }

    /** 규격의 수량은 소수 3자리 문자열이다("2.000"). */
    static String qty(BigDecimal value) {
        try {
            return value.setScale(3).toPlainString();
        } catch (ArithmeticException e) {
            throw ApiException.unavailable();
        }
    }

    static LocalDate date(String value) {
        try {
            if (value.startsWith("/Date(") && value.endsWith(")/")) {
                long millis = Long.parseLong(value.substring(6, value.length() - 2));
                return LocalDate.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
            }
            return value.length() == 10
                    ? LocalDate.parse(value)
                    : OffsetDateTime.parse(value).toLocalDate();
        } catch (DateTimeException | NumberFormatException e) {
            throw ApiException.unavailable();
        }
    }

    static Instant instant(String value) {
        String iso = value.replace(' ', 'T');
        try {
            if (iso.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+")) {
                return LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC);
            }
            return OffsetDateTime.parse(iso).toInstant();
        } catch (DateTimeException e) {
            throw ApiException.unavailable();
        }
    }
}
