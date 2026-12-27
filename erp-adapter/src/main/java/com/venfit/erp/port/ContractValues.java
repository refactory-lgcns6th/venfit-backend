package com.venfit.erp.port;

import com.venfit.erp.ApiException;
import com.venfit.erp.port.ErpModels.CompletedReceipt;
import com.venfit.erp.port.ErpModels.CompletedReceipts;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.JsonNode;

public final class ContractValues {

    private static final String KEY_PATTERN = "[0-9a-fA-F]{32}";
    private static final String REFERENCE_PATTERN = "[A-Za-z0-9_-]{1,64}";
    private static final String MAILBOX_PATTERN = "[A-Za-z0-9_.-]{1,64}";
    private static final String DATE_PATTERN = "[0-9]{4}-[0-9]{2}-[0-9]{2}";

    private static final Comparator<CompletedReceipt> RECEIPT_ORDER =
            Comparator.comparing(CompletedReceipt::completedOn)
                    .thenComparing(CompletedReceipt::orderNo)
                    .thenComparing(CompletedReceipt::lineNo);

    private ContractValues() {}

    public static String requireToken(String token) {
        if (token == null || token.isBlank()) {
            throw ApiException.authRequired();
        }
        return token;
    }

    public static String bearer(String token) {
        return "Bearer " + requireToken(token);
    }

    public static String validateKey(String key) {
        if (key == null || !key.matches(KEY_PATTERN)) {
            throw ApiException.validation();
        }
        return key;
    }

    public static String reference(String value) {
        if (!isReference(value)) {
            throw ApiException.validation();
        }
        return value;
    }

    public static boolean isReference(String value) {
        return value != null && value.matches(REFERENCE_PATTERN);
    }

    public static String bizNo(String value) {
        if (value == null) {
            throw ApiException.validation();
        }
        String digits = value.replaceAll("[^0-9]", "");
        if (digits.length() != 10) {
            throw ApiException.validation();
        }
        return digits;
    }

    public static String optionalBizNo(String value) {
        if (value == null) {
            return null;
        }
        String digits = value.replaceAll("[^0-9]", "");
        return digits.length() == 10 ? digits : null;
    }

    /** 앞 행이 사라져도 다음 쪽이 행을 건너뛰지 않게 마지막으로 준 행을 커서로 쓴다. */
    public static CompletedReceipts paginateReceipts(
            List<CompletedReceipt> all, String cursor, int pageSize) {
        var after = cursor == null ? null : receiptPosition(cursor);
        var rest =
                all.stream()
                        .sorted(RECEIPT_ORDER)
                        .filter(row -> after == null || RECEIPT_ORDER.compare(row, after) > 0)
                        .toList();
        if (rest.size() <= pageSize) {
            return new CompletedReceipts(rest, null);
        }
        var last = rest.get(pageSize - 1);
        String position =
                String.join("\n", last.completedOn().toString(), last.orderNo(), last.lineNo());
        return new CompletedReceipts(
                rest.subList(0, pageSize),
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(position.getBytes(StandardCharsets.UTF_8)));
    }

    private static CompletedReceipt receiptPosition(String cursor) {
        try {
            String[] parts =
                    new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
                            .split("\n", -1);
            if (parts.length == 3) {
                return new CompletedReceipt(
                        null, parts[1], parts[2], null, null, null, LocalDate.parse(parts[0]));
            }
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw ApiException.validation();
        }
        throw ApiException.validation();
    }

    public static LocalDate boundaryDate(String value) {
        if (value == null) {
            return null;
        }
        try {
            if (value.matches(DATE_PATTERN)) {
                return LocalDate.parse(value);
            }
        } catch (DateTimeParseException e) {
            throw ApiException.validation();
        }
        throw ApiException.validation();
    }

    public static String validateMailboxId(String mailboxId) {
        if (mailboxId == null || !mailboxId.matches(MAILBOX_PATTERN)) {
            throw ApiException.validation();
        }
        return mailboxId;
    }

    /** 품목행 번호는 문자열이다. "1"과 "00001"은 같은 행이다. */
    public static int lineNumber(JsonNode value) {
        if (value == null || !value.isString() || !value.stringValue().matches("[0-9]{1,9}")) {
            throw ApiException.validation();
        }
        return Integer.parseInt(value.stringValue());
    }

    /** 어댑터 하나는 사업장 하나를 맡는다. 다른 사업장을 물으면 접수 없음으로 답하지 않고 거절한다. */
    public static void requireSite(String configured, String requested) {
        if (requested != null && !configured.isBlank() && !configured.equals(requested)) {
            throw ApiException.validation();
        }
    }

    /** 토큰의 scope에 ERP 쓰기 권한이 있는지. */
    public static boolean hasWriteScope(JsonNode claims) {
        return List.of(claims.path("scope").stringValue("").trim().split("\\s+"))
                .contains("erp.write");
    }

    public static String header(String value) {
        if (required(value).indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw ApiException.validation();
        }
        return value;
    }

    public static String required(String value) {
        if (value == null || value.isBlank()) {
            throw ApiException.validation();
        }
        return value;
    }

    public static String present(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public static String normalizedName(String value) {
        return value.replaceAll("(?U)\\s+", "").toLowerCase(Locale.ROOT);
    }

    public static boolean includes(String value, String query) {
        return query == null || (value != null && value.contains(query));
    }
}
