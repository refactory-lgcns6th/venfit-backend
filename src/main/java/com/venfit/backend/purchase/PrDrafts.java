package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.LineInput;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 구매요청 초안의 발급, 조회, 저장과 품목행 수정·삭제. 버전 비교(lock)와 상태 판정(saved)은 초안을 고치는 모든 API가 함께 쓴다. */
@Service
public class PrDrafts {

    private static final Set<String> FIELDS =
            Set.of(
                    "itemName",
                    "specs",
                    "requestedQty",
                    "requestedUom",
                    "requestedDeliveryDate",
                    "erpItemCode");

    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    PrDrafts(Access access, JdbcClient jdbc, JsonMapper json) {
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Draft(UUID purchaseRequestId, int versionNo) {}

    /** confirmedAt은 지금 버전을 확인한 시각이다. */
    record Detail(
            UUID purchaseRequestId,
            int versionNo,
            String status,
            List<DetailLine> lines,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant confirmedAt) {}

    /** holdReason은 지금 보류 중인 행에만 있다. */
    record DetailLine(
            UUID purchaseRequestLineId,
            int lineNo,
            String rawText,
            String itemName,
            JsonNode specs,
            UUID termId,
            String erpItemCode,
            String lineStatus,
            String requestedQty,
            String requestedUom,
            String erpQty,
            String erpUom,
            JsonNode conversionEvidence,
            @JsonInclude(JsonInclude.Include.NON_NULL) String holdReason,
            LocalDate requestedDeliveryDate,
            List<String> missingFields,
            List<String> needsReconfirm) {}

    record Save(@NotNull Integer versionNo, @NotEmpty List<@NotNull @Valid SaveLine> lines) {}

    record SaveLine(
            UUID purchaseRequestLineId,
            @NotNull @Positive Integer lineNo,
            @NotBlank String rawText,
            String itemName,
            @Valid Specs specs,
            @Positive @Digits(integer = 15, fraction = 3) BigDecimal requestedQty,
            String requestedUom,
            LocalDate requestedDeliveryDate,
            UUID termId,
            @NotNull List<String> missingFields)
            implements LineInput {}

    record Specs(List<String> category, List<@NotNull @Valid Spec> specList) {}

    /**
     * U-011의 본문. 보내지 않은 항목은 null이고, null이나 빈 값을 보낸 항목은 빈 Optional이라 거절한다. record로 받으면 보내지 않은 항목도 빈
     * Optional이 된다.
     */
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    static class Change {
        Optional<@NotBlank String> itemName;
        Optional<@NotNull @Valid Specs> specs;
        Optional<@NotNull @Positive @Digits(integer = 15, fraction = 3) BigDecimal> requestedQty;
        Optional<@NotBlank String> requestedUom;
        Optional<@NotNull LocalDate> requestedDeliveryDate;
    }

    record Changed(
            UUID purchaseRequestId, int versionNo, DetailLine line, List<String> needsReconfirm) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Spec(
            @NotBlank String specName,
            String unit,
            JsonNode value,
            JsonNode minValue,
            JsonNode maxValue,
            JsonNode categorical) {

        /** 앞뒤 공백만 다른 이름은 같은 규격이다. */
        Spec {
            specName = text(specName);
        }

        boolean answered() {
            return filled(value) || filled(minValue) || filled(maxValue) || filled(categorical);
        }

        /** 값, 범위, 분류값 중 한 가지만 받고, 각 값은 객체나 배열이 아니어야 한다. */
        private boolean wellFormed() {
            long kinds =
                    Stream.of(
                                    filled(value),
                                    filled(minValue) || filled(maxValue),
                                    filled(categorical))
                            .filter(sent -> sent)
                            .count();
            return kinds == 1
                    && Stream.of(value, minValue, maxValue, categorical)
                            .noneMatch(node -> filled(node) && node.isContainer());
        }

        /** 값 없이 단위만 보낸 답. */
        private boolean unitOnly() {
            return !answered() && text(unit) != null;
        }

        /** 보내지 않은 단위와 경계는 저장된 값을 지킨다. 남는 값의 단위가 다른 단위로 바뀌면 값의 뜻이 달라져 거절한다. */
        Spec over(Spec old) {
            String oldUnit = old == null ? null : text(old.unit());
            String newUnit = kept(text(unit), oldUnit);
            boolean otherUnit = oldUnit != null && !oldUnit.equals(newUnit);
            if (unitOnly()) {
                if (old == null || otherUnit) {
                    throw invalid("specs");
                }
                return new Spec(
                        specName,
                        newUnit,
                        old.value(),
                        old.minValue(),
                        old.maxValue(),
                        old.categorical());
            }
            if (!wellFormed()) {
                throw invalid("specs");
            }
            boolean bothRanges = old != null && range() && old.range();
            if (bothRanges
                    && otherUnit
                    && (filled(old.minValue()) && !filled(minValue)
                            || filled(old.maxValue()) && !filled(maxValue))) {
                throw invalid("specs");
            }
            JsonNode min = kept(orNull(minValue), bothRanges ? old.minValue() : null);
            JsonNode max = kept(orNull(maxValue), bothRanges ? old.maxValue() : null);
            BigDecimal low = number(min);
            BigDecimal high = number(max);
            // 물려받은 경계까지 합친 범위가 숫자이고 순서가 맞아야 한다
            if (min != null && low == null
                    || max != null && high == null
                    || low != null && high != null && low.compareTo(high) > 0) {
                throw invalid("specs");
            }
            return new Spec(specName, newUnit, orNull(value), min, max, orNull(categorical));
        }

        /** 문자열로 온 숫자도 읽는다. 숫자가 아니면 null이다. */
        private static BigDecimal number(JsonNode node) {
            if (!filled(node) || !node.isValueNode()) {
                return null;
            }
            try {
                return new BigDecimal(node.asString().strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private boolean range() {
            return !filled(value) && !filled(categorical) && answered();
        }

        /** 빈 배열과 빈 객체는 답이 없는 것이 아니라 잘못된 값이라 wellFormed가 거절한다. */
        private static boolean filled(JsonNode node) {
            return node != null
                    && !node.isNull()
                    && !(node.isString() && node.asString().isBlank());
        }

        private static JsonNode orNull(JsonNode node) {
            return filled(node) ? node : null;
        }
    }

    private record Line(
            UUID id,
            int lineNo,
            String rawText,
            String itemName,
            String specs,
            String erpItemCode,
            BigDecimal requestedQty,
            String requestedUom,
            BigDecimal erpQty,
            LocalDate requestedDeliveryDate,
            UUID termId,
            String lineStatus,
            boolean specsMissing,
            String reconfirmFields,
            String holdReason,
            boolean closed) {

        boolean reconfirms(String field) {
            return List.of(reconfirmFields.split(",")).contains(field);
        }
    }

    /**
     * 요청자 채팅의 실행에 이 대화에서 이어갈 구매요청을 연결한다. 없으면 품목행이 없는 초안을 만든다. 초안 ID를 에이전트에 알릴 길이 R-01뿐이라 턴을 보내기 전에
     * 정한다. 다시 시작한 실행은 처음 연결한 것을 그대로 쓴다. 부른 쪽이 대화를 잠근 트랜잭션에서 부른다.
     */
    public Draft open(UUID conversationId, UUID taskRunId, String requester) {
        Draft draft =
                jdbc.sql(
                                """
                                SELECT p.purchase_request_id, p.version AS version_no FROM venfit.purchase_request p
                                JOIN venfit.task_run t ON t.task_run_id = ?
                                WHERE p.tenant_id = ? AND p.conversation_id = ? AND p.requester_emp_no = ?
                                  AND CASE WHEN t.purchase_request_id IS NULL THEN p.status NOT IN ('REGISTERED', 'CANCELLED', 'DELETED')
                                           ELSE p.purchase_request_id = t.purchase_request_id END
                                ORDER BY p.created_at DESC LIMIT 1\
                                """)
                        .params(taskRunId, access.tenantId(), conversationId, requester)
                        .query(Draft.class)
                        .optional()
                        .orElseGet(() ->
                                jdbc.sql(
                                                """
                                                INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status)
                                                VALUES (?, ?, ?, 'DRAFTING') RETURNING purchase_request_id, version AS version_no\
                                                """)
                                        .params(access.tenantId(), conversationId, requester)
                                        .query(Draft.class)
                                        .single());
        jdbc.sql("UPDATE venfit.task_run SET purchase_request_id = ? WHERE task_run_id = ?")
                .params(draft.purchaseRequestId(), taskRunId)
                .update();
        return draft;
    }

    /** 구매 요청자의 사번. */
    String requester() {
        var user = access.currentUser();
        if (!user.roles().contains(Role.REQUESTER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 요청자만 할 수 있습니다.");
        }
        return user.empNo();
    }

    /** U-010. 채팅만 하고 저장하지 않은 빈 초안은 U-021처럼 없는 것이다. 버전과 품목행은 같은 시점의 것이다. */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    Detail read(UUID id, String requester) {
        record Header(int version, String status, OffsetDateTime confirmedAt) {}
        Header header =
                jdbc.sql(
                                """
                                SELECT version, status, CASE WHEN confirmed_version = version THEN confirmed_at END AS confirmed_at
                                FROM venfit.purchase_request p WHERE tenant_id = ? AND purchase_request_id = ? AND requester_emp_no = ?
                                  AND (status <> 'DRAFTING' OR EXISTS (SELECT 1 FROM venfit.purchase_request_line l WHERE l.purchase_request_id = p.purchase_request_id))\
                                """)
                        .params(access.tenantId(), id, requester)
                        .query(Header.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        List<DetailLine> lines =
                jdbc.sql(
                                """
                                SELECT purchase_request_line_id, line_no, raw_text, item_name, specs, term_id, erp_item_code, line_status, requested_qty, requested_uom,
                                       erp_qty, erp_uom, conversion_evidence, CASE WHEN line_status = 'QTY_HOLD' THEN hold_reason END AS hold_reason, requested_delivery_date,
                                       COALESCE(missing_fields, '{}') AS missing_fields, COALESCE(reconfirm_fields, '{}') AS reconfirm_fields
                                FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ? AND closed_at IS NULL ORDER BY line_no\
                                """)
                        .params(access.tenantId(), id)
                        .query((rs, i) -> detailLine(rs))
                        .list();
        return new Detail(
                id,
                header.version(),
                header.status(),
                lines,
                header.confirmedAt() == null ? null : header.confirmedAt().toInstant());
    }

    private DetailLine detailLine(ResultSet rs) throws SQLException {
        String specs = rs.getString("specs");
        String evidence = rs.getString("conversion_evidence");
        return new DetailLine(
                rs.getObject("purchase_request_line_id", UUID.class),
                rs.getInt("line_no"),
                rs.getString("raw_text"),
                rs.getString("item_name"),
                specs == null ? null : json.readTree(specs),
                rs.getObject("term_id", UUID.class),
                rs.getString("erp_item_code"),
                rs.getString("line_status"),
                rs.getString("requested_qty"),
                rs.getString("requested_uom"),
                rs.getString("erp_qty"),
                rs.getString("erp_uom"),
                evidence == null ? null : json.readTree(evidence),
                rs.getString("hold_reason"),
                rs.getObject("requested_delivery_date", LocalDate.class),
                List.of((String[]) rs.getArray("missing_fields").getArray()),
                List.of((String[]) rs.getArray("reconfirm_fields").getArray()));
    }

    /** U-011. 보낸 항목은 저장된 값과 같아도 요청자가 확인한 것이다. */
    @Transactional
    Changed changeLine(UUID id, UUID lineId, String requester, String ifMatch, Change change) {
        record Kept(int lineNo, String rawText) {}
        Kept kept =
                jdbc.sql(
                                "SELECT line_no, raw_text FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ? AND purchase_request_line_id = ?")
                        .params(access.tenantId(), id, lineId)
                        .query(Kept.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        lock(id, requester, ifMatch);
        Set<String> confirmed =
                Stream.of(
                                change.itemName == null ? null : "itemName",
                                change.specs == null ? null : "specs",
                                change.requestedQty == null ? null : "requestedQty",
                                change.requestedUom == null ? null : "requestedUom",
                                change.requestedDeliveryDate == null
                                        ? null
                                        : "requestedDeliveryDate")
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
        if (confirmed.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "고칠 항목을 보내 주세요.");
        }
        Specs specs = value(change.specs);
        if (specs != null && (blank(specs) || hasNul(specs))) {
            throw invalid("specs");
        }
        var line =
                new SaveLine(
                        lineId,
                        kept.lineNo(),
                        kept.rawText(),
                        checkedText("itemName", value(change.itemName)),
                        specs,
                        value(change.requestedQty),
                        checkedText("requestedUom", value(change.requestedUom)),
                        value(change.requestedDeliveryDate),
                        null,
                        List.of());
        Draft draft = write(id, lineId, List.of(line), confirmed);
        DetailLine after =
                read(id, requester).lines().stream()
                        .filter(l -> l.purchaseRequestLineId().equals(lineId))
                        .findFirst()
                        .orElseThrow();
        return new Changed(id, draft.versionNo(), after, after.needsReconfirm());
    }

    private static <T> T value(Optional<T> sent) {
        return sent == null ? null : sent.orElse(null);
    }

    private static String checkedText(String field, String value) {
        if (hasNul(value)) {
            throw invalid(field);
        }
        return value;
    }

    /** PostgreSQL은 NUL 문자를 저장하지 못한다. */
    private static boolean hasNul(String value) {
        return value != null && value.indexOf(0) >= 0;
    }

    private boolean hasNul(Specs specs) {
        JsonNode node = json.valueToTree(specs);
        return hasNul(node);
    }

    private static boolean hasNul(JsonNode node) {
        if (node.isString()) {
            return hasNul(node.asString());
        }
        if (node.isObject()) {
            return node.properties().stream()
                    .anyMatch(field -> hasNul(field.getKey()) || hasNul(field.getValue()));
        }
        return node.valueStream().anyMatch(PrDrafts::hasNul);
    }

    /** 답이 없는 규격이 섞였거나 분류도 규격도 없다. 초안 조회는 분류가 없으면 빈 목록을 주므로 빈 분류만으로는 거절하지 않는다. */
    private static boolean blank(Specs specs) {
        int sent = specs.specList() == null ? 0 : specs.specList().size();
        return answers(specs).size() < sent
                || sent == 0
                        && (specs.category() == null
                                || specs.category().stream().allMatch(c -> text(c) == null));
    }

    /** U-012. 행은 지우지 않고 종료한다. */
    @Transactional
    Draft deleteLine(UUID id, UUID lineId, String requester, String ifMatch) {
        // 이미 종료한 행도 이 구매요청의 행이다. 동시에 지웠으면 lock이 버전 불일치로 답한다
        boolean belongs =
                jdbc.sql(
                                "SELECT EXISTS (SELECT 1 FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ? AND purchase_request_line_id = ?)")
                        .params(access.tenantId(), id, lineId)
                        .query(Boolean.class)
                        .single();
        if (!belongs) {
            throw RfqLines.notFound();
        }
        lock(id, requester, ifMatch);
        int closed =
                jdbc.sql(
                                """
                                UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED', updated_at = now()
                                WHERE tenant_id = ? AND purchase_request_id = ? AND purchase_request_line_id = ? AND closed_at IS NULL\
                                """)
                        .params(access.tenantId(), id, lineId)
                        .update();
        if (closed == 0) {
            throw RfqLines.notFound();
        }
        boolean left =
                jdbc.sql(
                                "SELECT EXISTS (SELECT 1 FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ? AND closed_at IS NULL)")
                        .params(access.tenantId(), id)
                        .query(Boolean.class)
                        .single();
        if (!left) {
            throw new ApiException(ErrorCode.LAST_LINE, "마지막 품목은 지울 수 없습니다. 초안을 취소해 주세요.");
        }
        return saved(id);
    }

    /** T-03. 보낸 품목행만 바꾼다. 응답에 품목행 ID가 없어 에이전트는 lineNo로도 기존 행을 가리킨다. */
    @Transactional
    Draft save(ToolRun run, UUID id, UUID headerLineId, String ifMatch, Save request) {
        boolean linked =
                jdbc.sql(
                                "SELECT EXISTS (SELECT 1 FROM venfit.task_run WHERE task_run_id = ? AND tenant_id = ? AND purchase_request_id = ?)")
                        .params(run.taskRunId(), access.tenantId(), id)
                        .query(Boolean.class)
                        .single();
        if (!linked) {
            throw RfqLines.notFound();
        }
        if (lock(id, run.actor(), ifMatch) != request.versionNo()) {
            throw stale();
        }
        return write(id, headerLineId, request.lines(), Set.of());
    }

    /** confirmed는 값이 그대로여도 확인한 것으로 볼 항목이다. */
    private Draft write(UUID id, UUID headerLineId, List<SaveLine> sent, Set<String> confirmed) {
        List<Line> lines =
                jdbc.sql(
                                """
                                SELECT purchase_request_line_id AS id, line_no, raw_text, item_name, specs::text, erp_item_code, requested_qty, requested_uom, erp_qty,
                                       requested_delivery_date, term_id, line_status,
                                       COALESCE('specs' = ANY (missing_fields), false) AS specs_missing,
                                       COALESCE(array_to_string(reconfirm_fields, ','), '') AS reconfirm_fields, hold_reason, closed_at IS NOT NULL AS closed
                                FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ?\
                                """)
                        .params(access.tenantId(), id)
                        .query(Line.class)
                        .list();
        Map<UUID, Map<String, Set<String>>> unconfirmed =
                jdbc.sql(
                                "SELECT COALESCE(resume_point -> 'unconfirmedSpecs', '{}')::text FROM venfit.purchase_request WHERE tenant_id = ? AND purchase_request_id = ?")
                        .params(access.tenantId(), id)
                        .query((rs, n) ->
                                json.readValue(
                                        rs.getString(1),
                                        new TypeReference<
                                                Map<UUID, Map<String, Set<String>>>>() {}))
                        .single();
        var numbers = new HashSet<Integer>();
        var targets = new HashSet<UUID>();
        for (SaveLine line : sent) {
            if (!numbers.add(line.lineNo())) {
                throw invalid("lineNo");
            }
            Line old = target(lines, line);
            if (old != null) {
                targets.add(old.id());
            }
            write(id, old, line, unconfirmed, confirmed);
        }
        // 헤더는 하나뿐이라 여러 행을 함께 고칠 때는 그중 하나면 된다
        if (headerLineId == null && !targets.isEmpty()) {
            throw invalid("X-Pr-Line-Id");
        }
        if (headerLineId != null && !targets.contains(headerLineId)) {
            throw RfqLines.notFound();
        }
        // 이 칸의 다른 키는 U-005의 이어쓰기 정보다
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET resume_point = COALESCE(resume_point, '{}') || jsonb_build_object('unconfirmedSpecs', ?::jsonb) WHERE tenant_id = ? AND purchase_request_id = ?")
                .params(json.writeValueAsString(unconfirmed), access.tenantId(), id)
                .update();
        return saved(id);
    }

    /** 요청자의 초안을 잠그고 고칠 수 있는 상태와 버전인지 확인한다. 부른 쪽의 트랜잭션이 끝날 때까지 다른 저장과 제출이 기다린다. */
    int lock(UUID id, String requester, String ifMatch) {
        record Current(int version, boolean editable) {}
        Current current =
                jdbc.sql(
                                """
                                SELECT p.version,
                                       p.status IN ('DRAFTING', 'ANSWER_WAIT', 'CONFIRM_WAIT')
                                       OR p.status = 'CORRECTION_WAIT' AND EXISTS (
                                           SELECT 1 FROM venfit.execution e
                                           WHERE e.tenant_id = p.tenant_id AND e.action = 'ERP_PR_CREATE' AND e.target_type = 'PURCHASE_REQUEST'
                                             AND e.target_id = p.purchase_request_id AND e.request_key = p.request_key AND e.status IN ('NOT_PROCESSED', 'REJECTED')) AS editable
                                FROM venfit.purchase_request p
                                WHERE p.tenant_id = ? AND p.purchase_request_id = ? AND p.requester_emp_no = ? FOR UPDATE OF p\
                                """)
                        .params(access.tenantId(), id, requester)
                        .query(Current.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        if (!current.editable()) {
            throw new ApiException(ErrorCode.DRAFT_NOT_EDITABLE, "지금은 고칠 수 없는 구매요청입니다.");
        }
        String version = Integer.toString(current.version());
        if (!List.of(version, '"' + version + '"').contains(ifMatch.strip())) {
            throw stale();
        }
        return current.version();
    }

    /** 고친 초안의 버전을 올리고, 남은 품목행 전체로 상태를 다시 정한다. 지웠거나 규격 재확인이 끝난 행의 미확인 규격 기록은 버린다. */
    Draft saved(UUID id) {
        return jdbc.sql(
                        """
                        UPDATE venfit.purchase_request p SET version = p.version + 1, wait_kind = NULL, wait_reason = NULL, updated_at = now(),
                            status = CASE WHEN EXISTS (
                                SELECT 1 FROM venfit.purchase_request_line l
                                WHERE l.purchase_request_id = p.purchase_request_id AND l.closed_at IS NULL
                                  AND (l.line_status <> 'READY' OR cardinality(l.missing_fields) > 0 OR cardinality(l.reconfirm_fields) > 0)) THEN 'ANSWER_WAIT' ELSE 'CONFIRM_WAIT' END,
                            resume_point = NULLIF(p.resume_point - 'unconfirmedSpecs' || COALESCE((
                                SELECT jsonb_build_object('unconfirmedSpecs', jsonb_object_agg(u.key, u.value))
                                FROM jsonb_each(p.resume_point -> 'unconfirmedSpecs') u
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id::text = u.key
                                WHERE l.purchase_request_id = p.purchase_request_id AND l.closed_at IS NULL AND 'specs' = ANY (l.reconfirm_fields)
                                HAVING count(*) > 0), '{}'), '{}')
                        WHERE p.tenant_id = ? AND p.purchase_request_id = ?
                        RETURNING p.purchase_request_id, p.version AS version_no\
                        """)
                .params(access.tenantId(), id)
                .query(Draft.class)
                .single();
    }

    /** 새 품목행이면 null. */
    private static Line target(List<Line> lines, SaveLine sent) {
        UUID id = sent.purchaseRequestLineId();
        if (id != null && lines.stream().noneMatch(l -> l.id().equals(id) && !l.closed())) {
            throw RfqLines.notFound();
        }
        Line line =
                lines.stream().filter(l -> l.lineNo() == sent.lineNo()).findFirst().orElse(null);
        if (id != null && (line == null || !line.id().equals(id))
                || line != null && line.closed()) {
            throw invalid("lineNo");
        }
        return line;
    }

    /** 새 품목행을 넣는다. 부른 쪽이 lock과 saved를 함께 부른다. */
    void add(UUID id, SaveLine line) {
        write(id, null, line, Map.of(), Set.of());
    }

    private void write(
            UUID id,
            Line old,
            SaveLine sent,
            Map<UUID, Map<String, Set<String>>> unconfirmed,
            Set<String> confirmed) {
        String itemName = kept(text(sent.itemName()), old == null ? null : old.itemName());
        BigDecimal qty = kept(sent.requestedQty(), old == null ? null : old.requestedQty());
        String uom = kept(text(sent.requestedUom()), old == null ? null : old.requestedUom());
        LocalDate date =
                kept(
                        sent.requestedDeliveryDate(),
                        old == null ? null : old.requestedDeliveryDate());
        // 비어 있던 품목명을 처음 채우는 것은 같은 품목의 보완이다
        boolean renamed = old != null && old.itemName() != null && !old.itemName().equals(itemName);
        JsonNode oldSpecs = old == null || old.specs() == null ? null : json.readTree(old.specs());
        JsonNode specs = specs(sent.specs(), oldSpecs);

        // 품목명이나 규격이 바뀌면 이전 품목코드가, 수량이나 단위가 바뀌면 이전 환산값이 맞지 않는다
        boolean sameItem =
                old != null
                        && Objects.equals(itemName, old.itemName())
                        && sameSpecs(specs, oldSpecs);
        String code = sameItem ? old.erpItemCode() : null;
        boolean sameQty =
                sameItem
                        && same(qty, old.requestedQty())
                        && Objects.equals(uom, old.requestedUom());
        // 환산값도 보류 사유도 없으면 유지한 코드로 U-014에서 다시 환산해야 한다
        boolean reselect =
                code != null && (!sameQty || old.erpQty() == null && old.holdReason() == null);
        UUID termId = kept(sent.termId(), renamed || old == null ? null : old.termId());
        boolean sameTerm = old != null && Objects.equals(termId, old.termId());
        if (termId != null && !sameTerm) {
            requireTerm(termId);
        }

        Map<String, Set<String>> specsLeft = Map.of();
        if (old != null && (renamed || old.reconfirms("specs"))) {
            specsLeft =
                    unconfirmed(
                            renamed ? null : unconfirmed.get(old.id()),
                            oldSpecs,
                            specs,
                            json.valueToTree(new Specs(null, answers(sent.specs()))),
                            confirmed.contains("specs"));
            unconfirmed.put(old.id(), specsLeft);
        }
        List<String> reconfirm =
                old == null
                        ? List.of()
                        : reconfirm(
                                old,
                                renamed,
                                itemName,
                                specsLeft.isEmpty(),
                                qty,
                                uom,
                                date,
                                code,
                                reselect,
                                confirmed);
        // 이미 있던 규격의 값이나 분류만 바뀌면 빠진 규격은 여전히 누락이다. 품목이 바뀌면 남은 규격은 재확인하고 누락은 에이전트가 다시 판단한다
        boolean specsMissing =
                sent.missingFields().contains("specs")
                        || old != null && old.reconfirms("specs") && entries(specs).isEmpty()
                        || old != null
                                && old.specsMissing()
                                && (!renamed || entries(specs).isEmpty())
                                && names(oldSpecs).containsAll(names(specs));
        List<String> missing = missing(sent, itemName, specsMissing, qty, uom, date, code);
        missing.removeAll(reconfirm);
        String status;
        if (sameItem && "ITEM_UNREGISTERED".equals(old.lineStatus())) {
            status = "ITEM_UNREGISTERED";
        } else if (!reconfirm.isEmpty()
                || missing.stream().anyMatch(f -> !"erpItemCode".equals(f))) {
            status = "NEEDS_ANSWER";
        } else if (code == null) {
            status = "ITEM_LOOKUP_WAIT";
        } else {
            status = old.erpQty() != null ? "READY" : "QTY_HOLD";
        }
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line AS l (tenant_id, purchase_request_id, line_no, raw_text, item_name, specs, requested_qty, requested_uom,
                            requested_delivery_date, term_id, erp_item_code, missing_fields, reconfirm_fields, line_status)
                        VALUES (:tenant, :request, :lineNo, :rawText, :itemName, :specs::jsonb, :qty, :uom, :date, :termId, :code, :missing, :reconfirm, :status)
                        ON CONFLICT (purchase_request_id, line_no) DO UPDATE SET
                            item_name = EXCLUDED.item_name, specs = EXCLUDED.specs, requested_qty = EXCLUDED.requested_qty, requested_uom = EXCLUDED.requested_uom,
                            requested_delivery_date = EXCLUDED.requested_delivery_date, term_id = EXCLUDED.term_id, erp_item_code = EXCLUDED.erp_item_code,
                            missing_fields = EXCLUDED.missing_fields, reconfirm_fields = EXCLUDED.reconfirm_fields, line_status = EXCLUDED.line_status,
                            bundle_version = CASE WHEN :sameTerm THEN l.bundle_version END,
                            expression_version = CASE WHEN :sameTerm THEN l.expression_version END,
                            embedding_version = CASE WHEN :sameTerm THEN l.embedding_version END,
                            item_lookup_ref = CASE WHEN :sameItem THEN l.item_lookup_ref END,
                            erp_qty = CASE WHEN :sameQty THEN l.erp_qty END,
                            erp_uom = CASE WHEN :sameQty THEN l.erp_uom END,
                            conversion_evidence = CASE WHEN :sameQty THEN l.conversion_evidence END,
                            hold_reason = CASE WHEN :sameQty THEN l.hold_reason END,
                            updated_at = now()\
                        """)
                .param("tenant", access.tenantId())
                .param("request", id)
                .param("lineNo", sent.lineNo())
                .param("rawText", sent.rawText())
                .param("itemName", itemName)
                .param("specs", specs == null ? null : json.writeValueAsString(specs))
                .param("qty", qty)
                .param("uom", uom)
                .param("date", date)
                .param("termId", termId)
                .param("code", code)
                .param("missing", missing.toArray(String[]::new))
                .param("reconfirm", reconfirm.toArray(String[]::new))
                .param("status", status)
                .param("sameTerm", sameTerm)
                .param("sameItem", sameItem)
                .param("sameQty", sameQty)
                .update();
    }

    /** 값이나 단위를 보낸 규격. 둘 다 없으면 답하지 않은 것이다. */
    private static List<Spec> answers(Specs sent) {
        return sent == null || sent.specList() == null
                ? List.of()
                : sent.specList().stream().filter(s -> s.answered() || s.unitOnly()).toList();
    }

    /** 답한 규격만 이름별로 더하거나 바꾼다. 빠진 규격과 빈 값은 품목이 바뀌어도 저장된 값을 지우지 않는다. 한 품목행에 같은 이름을 둘 이상 보내면 거절한다. */
    private JsonNode specs(Specs sent, JsonNode old) {
        if (sent == null) {
            return old;
        }
        if (sent.specList() != null
                && sent.specList().stream().map(Spec::specName).distinct().count()
                        < sent.specList().size()) {
            throw invalid("specs");
        }
        List<String> category =
                sent.category() == null
                        ? List.of()
                        : sent.category().stream().filter(c -> text(c) != null).toList();
        List<Spec> answered = answers(sent);
        if (category.isEmpty() && answered.isEmpty()) {
            return old;
        }
        Specs base =
                old == null || !old.isObject()
                        ? new Specs(null, null)
                        : json.treeToValue(old, Specs.class);
        List<Spec> before = base.specList() == null ? List.of() : base.specList();
        // 같은 값을 다시 보내도 바뀐 것으로 보이지 않게 저장된 순서를 지킨다
        var merged = new ArrayList<Spec>();
        Stream.concat(before.stream(), answered.stream())
                .map(Spec::specName)
                .distinct()
                .forEach(name -> {
                    List<Spec> olds = named(before, name);
                    List<Spec> news = named(answered, name);
                    if (news.isEmpty()) {
                        merged.addAll(olds);
                        return;
                    }
                    // 저장된 같은 이름이 여럿이면 어느 규격의 답인지 알 수 없다
                    if (olds.size() > 1) {
                        throw invalid("specs");
                    }
                    merged.add(news.getFirst().over(olds.isEmpty() ? null : olds.getFirst()));
                });
        var specs =
                new Specs(
                        category.isEmpty() && base.category() != null ? base.category() : category,
                        merged);
        // 저장된 값과 비교할 수 있게 같은 모양으로 읽는다
        return json.readTree(json.writeValueAsString(specs));
    }

    /** 분류를 뺀 규격 값. 비었으면 null이다. */
    private static JsonNode specList(JsonNode specs) {
        JsonNode list = specs == null ? null : specs.get("specList");
        return list == null || list.isEmpty() ? null : list;
    }

    /**
     * 요청자가 다시 확인할 항목. 품목이 바뀌면 이전 품목의 규격·수량·단위가 들어가고, 저장된 값과 다른 값을 받은 항목만 빠진다. 같은 값은 에이전트가 되보낸 것과
     * 요청자의 확인을 구분할 수 없어 남긴다. 요청자가 직접 보낸 confirmed는 같은 값이어도 빠진다. 품목코드는 U-014만 뺀다. 지워진 값은 재확인이 아니라
     * 누락이다.
     */
    private static List<String> reconfirm(
            Line old,
            boolean renamed,
            String itemName,
            boolean specsConfirmed,
            BigDecimal qty,
            String uom,
            LocalDate date,
            String code,
            boolean reselect,
            Set<String> confirmed) {
        var fields = new LinkedHashSet<String>(List.of(old.reconfirmFields().split(",")));
        if (renamed) {
            fields.addAll(List.of("specs", "requestedQty", "requestedUom"));
        }
        if (reselect) {
            fields.add("erpItemCode");
        }
        fields.removeIf(field ->
                switch (field) {
                    case "specs" -> specsConfirmed;
                    case String f when confirmed.contains(f) -> true;
                    case "itemName" -> itemName == null || !itemName.equals(old.itemName());
                    case "requestedQty" -> qty == null || !same(qty, old.requestedQty());
                    case "requestedUom" -> uom == null || !uom.equals(old.requestedUom());
                    case "requestedDeliveryDate" ->
                            date == null || !date.equals(old.requestedDeliveryDate());
                    case "erpItemCode" -> code == null;
                    default -> field.isEmpty();
                });
        return List.copyOf(fields);
    }

    /**
     * 이전 품목에서 물려받아 아직 확인하지 않은 규격. 규격 이름마다 남은 부분(value, unit 등)을 적는다. 저장된 것과 다른 값을 받은 규격에서 이번에 보낸
     * 부분만 빠진다. 요청자가 직접 보냈으면(confirmed) 같은 값이어도 빠진다. 맞는 기록이 없으면 저장된 규격 전부를 확인 전으로 본다.
     */
    private static Map<String, Set<String>> unconfirmed(
            Map<String, Set<String>> recorded,
            JsonNode old,
            JsonNode specs,
            JsonNode sent,
            boolean confirmed) {
        Map<String, Set<String>> all = parts(old);
        Map<String, Set<String>> left = recorded == null ? all : common(all, recorded);
        left = common(left.isEmpty() ? all : left, parts(specs));
        left.forEach((name, parts) -> {
            if (confirmed && named(sent, name).findAny().isPresent()
                    || named(specs, name).noneMatch(s -> has(entries(old), s))) {
                parts.removeIf(part -> named(sent, name).allMatch(s -> Spec.filled(s.get(part))));
            }
        });
        left.values().removeIf(Set::isEmpty);
        return left;
    }

    private static Map<String, Set<String>> parts(JsonNode specs) {
        var parts = new TreeMap<String, Set<String>>();
        for (JsonNode spec : entries(specs)) {
            var filled = new TreeSet<>(spec.propertyNames());
            filled.removeIf(part -> "specName".equals(part) || !Spec.filled(spec.get(part)));
            parts.computeIfAbsent(name(spec), n -> new TreeSet<>()).addAll(filled);
        }
        return parts;
    }

    private static Map<String, Set<String>> common(
            Map<String, Set<String>> a, Map<String, Set<String>> b) {
        var common = new TreeMap<String, Set<String>>();
        a.forEach((name, parts) -> {
            var both = new TreeSet<>(parts);
            both.retainAll(b.getOrDefault(name, Set.of()));
            if (!both.isEmpty()) {
                common.put(name, both);
            }
        });
        return common;
    }

    private static boolean has(List<JsonNode> entries, JsonNode entry) {
        return entries.stream().anyMatch(e -> sameSpecs(e, entry));
    }

    private static boolean sameSpecs(JsonNode a, JsonNode b) {
        return a == null || b == null ? a == b : a.equals((x, y) -> sameValue(x, y) ? 0 : 1, b);
    }

    /** 8과 "8.0"처럼 표기만 다른 숫자와 앞뒤 공백만 다른 글자는 같은 값이다. */
    private static boolean sameValue(JsonNode a, JsonNode b) {
        BigDecimal x = Spec.number(a);
        BigDecimal y = Spec.number(b);
        if (x != null && y != null) {
            return same(x, y);
        }
        return a.isString() && b.isString()
                ? a.asString().strip().equals(b.asString().strip())
                : a.equals(b);
    }

    private static List<JsonNode> entries(JsonNode specs) {
        JsonNode list = specList(specs);
        return list == null ? List.of() : list.valueStream().toList();
    }

    private static List<String> names(JsonNode specs) {
        return entries(specs).stream().map(PrDrafts::name).toList();
    }

    private static String name(JsonNode spec) {
        return spec.path("specName").asString().strip();
    }

    private static Stream<JsonNode> named(JsonNode specs, String name) {
        return entries(specs).stream().filter(s -> name(s).equals(name));
    }

    private static List<Spec> named(List<Spec> specs, String name) {
        return specs.stream().filter(s -> s.specName().equals(name)).toList();
    }

    /** 값이 없는 필수 항목. 규격이 필수인지는 품목마다 달라 에이전트의 판단을 따르고, 나머지는 저장할 값으로 정한다. */
    private static List<String> missing(
            SaveLine sent,
            String itemName,
            boolean specsMissing,
            BigDecimal qty,
            String uom,
            LocalDate date,
            String code) {
        List<String> told = sent.missingFields();
        // 값을 보내면서 없다고 하면 모호한 값이다. 확인된 값으로 남기지 않는다.
        if (told.stream().anyMatch(f -> f == null || !FIELDS.contains(f))
                || told.contains("itemName") && text(sent.itemName()) != null
                || told.contains("requestedQty") && sent.requestedQty() != null
                || told.contains("requestedUom") && text(sent.requestedUom()) != null
                || told.contains("requestedDeliveryDate") && sent.requestedDeliveryDate() != null) {
            throw invalid("missingFields");
        }
        var missing = new ArrayList<String>();
        if (itemName == null) {
            missing.add("itemName");
        }
        if (specsMissing) {
            missing.add("specs");
        }
        if (qty == null) {
            missing.add("requestedQty");
        }
        if (uom == null) {
            missing.add("requestedUom");
        }
        if (date == null) {
            missing.add("requestedDeliveryDate");
        }
        if (code == null) {
            missing.add("erpItemCode");
        }
        return missing;
    }

    private void requireTerm(UUID termId) {
        boolean known =
                jdbc.sql(
                                "SELECT EXISTS (SELECT 1 FROM common_mirror.expression WHERE term_id = ? AND expression_type = 'item')")
                        .param(termId)
                        .query(Boolean.class)
                        .single();
        if (!known) {
            throw invalid("termId");
        }
    }

    private static <T> T kept(T sent, T old) {
        return sent == null ? old : sent;
    }

    private static boolean same(BigDecimal a, BigDecimal b) {
        return a == null || b == null ? a == b : a.compareTo(b) == 0;
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static ApiException stale() {
        return new ApiException(ErrorCode.VERSION_MISMATCH, "최신 구매요청 초안을 다시 확인해 주세요.");
    }

    private static ApiException invalid(String field) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "입력값을 확인해 주세요.", List.of(field));
    }
}
