package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.NulChars;
import com.venfit.backend.purchase.PrDrafts.SaveLine;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** U-015. 용역을 빼는 데 동의하면 그 턴에 연결된 초안에 부품·자재만 넣는다. */
@Service
public class ScopeConsents {

    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Validator validator;
    private final PrDrafts drafts;

    ScopeConsents(
            Access access, JdbcClient jdbc, JsonMapper json, Validator validator, PrDrafts drafts) {
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.validator = validator;
        this.drafts = drafts;
    }

    public enum Consent {
        AGREED,
        DECLINED
    }

    /** 거절이면 초안 정보가 없다. lines는 이 동의로 넣은 품목행의 지금 값이다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Result(
            Consent consent,
            UUID purchaseRequestId,
            Integer versionNo,
            List<ResultLine> lines,
            String status) {}

    public record ResultLine(
            UUID purchaseRequestLineId,
            int lineNo,
            String rawText,
            String itemName,
            String requestedQty,
            String requestedUom,
            List<String> missingFields) {}

    /** scope.consent.required의 내용. 에이전트가 만든 값이라 저장된 것도 검사한다. */
    record Asked(
            @NotEmpty List<@NotNull @Valid Included> includedLines,
            @NotEmpty List<@NotBlank String> excludedServices) {}

    record Included(
            @NotBlank String rawText,
            String itemName,
            @Positive @Digits(integer = 15, fraction = 3) BigDecimal requestedQty,
            String requestedUom,
            @Valid PrDrafts.Specs specs,
            List<String> missingFields) {

        Included {
            missingFields = Objects.requireNonNullElse(missingFields, List.of());
        }

        SaveLine line(int lineNo) {
            return new SaveLine(
                    null,
                    lineNo,
                    rawText,
                    itemName,
                    specs,
                    requestedQty,
                    requestedUom,
                    null,
                    null,
                    missingFields);
        }
    }

    /** excluded_scope의 원소. 턴마다 하나라 같은 동의가 다시 온 것을 알 수 있다. */
    record Agreed(
            UUID turnId, List<String> excludedServices, Instant agreedAt, List<Integer> lineNos) {}

    private record Request(int version, String status, String excludedScope) {}

    /** event는 그 턴에 저장된 scope.consent.required다. 이미 동의한 턴이면 무엇을 보내도 처음 만든 초안을 돌려준다. */
    @Transactional
    public Result answer(UUID id, UUID turnId, Consent consent, String event) {
        String requester = access.currentUser().empNo();
        // 같은 동의가 동시에 와도 한 번만 넣도록 기록을 읽기 전에 잠근다
        Request request =
                jdbc.sql(
                                """
                                SELECT version, status, COALESCE(excluded_scope, '[]')::text AS excluded_scope
                                FROM venfit.purchase_request WHERE tenant_id = ? AND purchase_request_id = ? AND requester_emp_no = ? FOR UPDATE\
                                """)
                        .params(access.tenantId(), id, requester)
                        .query(Request.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        Agreed before =
                json
                        .readValue(request.excludedScope(), new TypeReference<List<Agreed>>() {})
                        .stream()
                        .filter(a -> turnId.equals(a.turnId()))
                        .findFirst()
                        .orElse(null);
        if (before != null) {
            return result(id, request.version(), request.status(), before.lineNos());
        }
        Asked asked = asked(event);
        if (consent == Consent.DECLINED) {
            return new Result(Consent.DECLINED, null, null, List.of(), null);
        }
        drafts.lock(id, requester, Integer.toString(request.version()));
        List<Integer> lineNos = add(id, asked.includedLines());
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET excluded_scope = COALESCE(excluded_scope, '[]') || ?::jsonb WHERE tenant_id = ? AND purchase_request_id = ?")
                .params(
                        json.writeValueAsString(
                                List.of(
                                        new Agreed(
                                                turnId,
                                                asked.excludedServices(),
                                                Instant.now(),
                                                lineNos))),
                        access.tenantId(),
                        id)
                .update();
        int version = drafts.saved(id).versionNo();
        String status =
                jdbc.sql(
                                "SELECT status FROM venfit.purchase_request WHERE tenant_id = ? AND purchase_request_id = ?")
                        .params(access.tenantId(), id)
                        .query(String.class)
                        .single();
        return result(id, version, status, lineNos);
    }

    /** 형식이 잘못됐으면 동의를 물은 적이 없는 턴으로 본다. 원문이 로그에 남지 않게 원인을 붙이지 않는다. */
    private Asked asked(String event) {
        Asked asked;
        try {
            asked = json.readValue(event, Asked.class);
        } catch (JacksonException e) {
            throw RfqLines.notFound();
        }
        // PostgreSQL은 NUL 글자를 받지 못한다
        if (asked == null
                || NulChars.in(json.valueToTree(asked))
                || !validator.validate(asked).isEmpty()) {
            throw RfqLines.notFound();
        }
        // 품목행을 넣을 때 코드로 거절할 형식도 동의를 처리하기 전에 거른다
        try {
            asked.includedLines().forEach(line -> drafts.check(line.line(1)));
        } catch (ApiException e) {
            throw RfqLines.notFound();
        }
        return asked;
    }

    /** 종료한 행의 번호도 다시 쓸 수 없어 전체에서 가장 큰 번호 다음부터 넣는다. */
    private List<Integer> add(UUID id, List<Included> lines) {
        int lineNo =
                jdbc.sql(
                                "SELECT COALESCE(max(line_no), 0) FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ?")
                        .params(access.tenantId(), id)
                        .query(Integer.class)
                        .single();
        var added = new ArrayList<Integer>();
        for (Included line : lines) {
            lineNo++;
            drafts.add(id, line.line(lineNo));
            added.add(lineNo);
        }
        return added;
    }

    private Result result(UUID id, int version, String status, List<Integer> lineNos) {
        var lines =
                jdbc.sql(
                                """
                                SELECT purchase_request_line_id, line_no, raw_text, item_name, requested_qty, requested_uom, COALESCE(missing_fields, '{}') AS missing_fields
                                FROM venfit.purchase_request_line
                                WHERE tenant_id = ? AND purchase_request_id = ? AND line_no = ANY (?) AND closed_at IS NULL ORDER BY line_no\
                                """)
                        .params(access.tenantId(), id, lineNos.toArray(Integer[]::new))
                        .query((rs, i) ->
                                new ResultLine(
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getInt("line_no"),
                                        rs.getString("raw_text"),
                                        rs.getString("item_name"),
                                        rs.getString("requested_qty"),
                                        rs.getString("requested_uom"),
                                        List.of(
                                                (String[])
                                                        rs.getArray("missing_fields").getArray())))
                        .list();
        return new Result(Consent.AGREED, id, version, lines, status);
    }
}
