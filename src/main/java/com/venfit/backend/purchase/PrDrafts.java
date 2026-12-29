package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 구매요청 초안의 발급과 저장. 버전 비교(lock)와 상태 판정(saved)은 초안을 고치는 모든 API가 함께 쓴다. */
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
            @NotNull List<String> missingFields) {}

    record Specs(List<String> category, List<@NotNull @Valid Spec> specList) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Spec(
            @NotBlank String specName,
            String unit,
            JsonNode value,
            JsonNode minValue,
            JsonNode maxValue,
            JsonNode categorical) {

        boolean answered() {
            return filled(value) || filled(minValue) || filled(maxValue) || filled(categorical);
        }

        /** 보내지 않은 단위와, 같은 단위의 범위에서 보내지 않은 쪽 경계는 저장된 값을 지킨다. */
        Spec over(Spec old) {
            String newUnit = kept(text(unit), old == null ? null : old.unit());
            boolean sameRange =
                    old != null && range() && old.range() && Objects.equals(newUnit, old.unit());
            JsonNode min = kept(orNull(minValue), sameRange ? old.minValue() : null);
            JsonNode max = kept(orNull(maxValue), sameRange ? old.maxValue() : null);
            BigDecimal low = number(min);
            BigDecimal high = number(max);
            if (low != null && high != null && low.compareTo(high) > 0) {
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

        private static boolean filled(JsonNode node) {
            return node != null
                    && !node.isNull()
                    && !(node.isContainer() && node.isEmpty())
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
            boolean closed) {}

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

    /** T-03. 보낸 품목행만 바꾼다. 응답에 품목행 ID가 없어 에이전트는 lineNo로도 기존 행을 가리킨다. */
    @Transactional
    Draft save(ToolRun run, UUID id, String ifMatch, Save request) {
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
        List<Line> lines =
                jdbc.sql(
                                """
                                SELECT purchase_request_line_id AS id, line_no, raw_text, item_name, specs::text, erp_item_code, requested_qty, requested_uom, erp_qty,
                                       requested_delivery_date, term_id, line_status,
                                       COALESCE('specs' = ANY (missing_fields), false) AS specs_missing, closed_at IS NOT NULL AS closed
                                FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ?\
                                """)
                        .params(access.tenantId(), id)
                        .query(Line.class)
                        .list();
        var numbers = new HashSet<Integer>();
        for (SaveLine line : request.lines()) {
            if (!numbers.add(line.lineNo())) {
                throw invalid("lineNo");
            }
            write(id, target(lines, line), line);
        }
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
        if (!ifMatch.replace("\"", "").strip().equals(Integer.toString(current.version()))) {
            throw stale();
        }
        return current.version();
    }

    /** 고친 초안의 버전을 올리고, 남은 품목행 전체로 상태를 다시 정한다. */
    Draft saved(UUID id) {
        return jdbc.sql(
                        """
                        UPDATE venfit.purchase_request p SET version = p.version + 1, wait_kind = NULL, wait_reason = NULL, updated_at = now(),
                            status = CASE WHEN EXISTS (
                                SELECT 1 FROM venfit.purchase_request_line l
                                WHERE l.purchase_request_id = p.purchase_request_id AND l.closed_at IS NULL
                                  AND (l.line_status <> 'READY' OR cardinality(l.missing_fields) > 0)) THEN 'ANSWER_WAIT' ELSE 'CONFIRM_WAIT' END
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

    private void write(UUID id, Line old, SaveLine sent) {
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
        JsonNode specs = specs(sent.specs(), oldSpecs, renamed);

        // 품목명이나 규격이 바뀌면 이전 품목코드가, 수량이나 단위가 바뀌면 이전 환산값이 맞지 않는다
        boolean sameItem =
                old != null
                        && Objects.equals(itemName, old.itemName())
                        && Objects.equals(specs, oldSpecs);
        String code = sameItem ? old.erpItemCode() : null;
        boolean sameQty =
                sameItem
                        && same(qty, old.requestedQty())
                        && Objects.equals(uom, old.requestedUom());
        UUID termId = kept(sent.termId(), renamed || old == null ? null : old.termId());
        boolean sameTerm = old != null && Objects.equals(termId, old.termId());
        if (termId != null && !sameTerm) {
            requireTerm(termId);
        }

        // 규격 값이 달라지지 않았으면 분류나 다른 항목을 보완해도 규격은 여전히 누락이다
        boolean specsMissing =
                sent.missingFields().contains("specs")
                        || old != null
                                && old.specsMissing()
                                && !renamed
                                && Objects.equals(specList(specs), specList(oldSpecs));
        List<String> missing = missing(sent, itemName, specsMissing, qty, uom, date, code);
        String status;
        if (sameItem && "ITEM_UNREGISTERED".equals(old.lineStatus())) {
            status = "ITEM_UNREGISTERED";
        } else if (missing.stream().anyMatch(f -> !"erpItemCode".equals(f))) {
            status = "NEEDS_ANSWER";
        } else if (code == null) {
            status = "ITEM_LOOKUP_WAIT";
        } else {
            status = sameQty && old.erpQty() != null ? "READY" : "QTY_HOLD";
        }
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line AS l (tenant_id, purchase_request_id, line_no, raw_text, item_name, specs, requested_qty, requested_uom,
                            requested_delivery_date, term_id, erp_item_code, missing_fields, line_status)
                        VALUES (:tenant, :request, :lineNo, :rawText, :itemName, :specs::jsonb, :qty, :uom, :date, :termId, :code, :missing, :status)
                        ON CONFLICT (purchase_request_id, line_no) DO UPDATE SET
                            item_name = EXCLUDED.item_name, specs = EXCLUDED.specs, requested_qty = EXCLUDED.requested_qty, requested_uom = EXCLUDED.requested_uom,
                            requested_delivery_date = EXCLUDED.requested_delivery_date, term_id = EXCLUDED.term_id, erp_item_code = EXCLUDED.erp_item_code,
                            missing_fields = EXCLUDED.missing_fields, line_status = EXCLUDED.line_status,
                            bundle_version = CASE WHEN :sameTerm THEN l.bundle_version END,
                            expression_version = CASE WHEN :sameTerm THEN l.expression_version END,
                            embedding_version = CASE WHEN :sameTerm THEN l.embedding_version END,
                            item_lookup_ref = CASE WHEN :sameItem THEN l.item_lookup_ref END,
                            erp_qty = CASE WHEN :sameQty THEN l.erp_qty END,
                            erp_uom = CASE WHEN :sameQty THEN l.erp_uom END,
                            conversion_evidence = CASE WHEN :sameQty THEN l.conversion_evidence END,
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
                .param("status", status)
                .param("sameTerm", sameTerm)
                .param("sameItem", sameItem)
                .param("sameQty", sameQty)
                .update();
    }

    /**
     * 답한 규격만 이름별로 더하거나 바꾼다. 빠진 규격과 빈 값은 확인된 값을 지우지 않는다. 품목이 바뀌었으면 보낸 규격으로 갈아 끼우고, 보내지 않았으면 그대로 둔다.
     */
    private JsonNode specs(Specs sent, JsonNode old, boolean renamed) {
        if (sent == null) {
            return old;
        }
        List<String> category =
                sent.category() == null
                        ? List.of()
                        : sent.category().stream().filter(c -> text(c) != null).toList();
        List<Spec> answered =
                sent.specList() == null
                        ? List.of()
                        : sent.specList().stream().filter(Spec::answered).toList();
        if (category.isEmpty() && answered.isEmpty()) {
            return old;
        }
        Specs base =
                renamed || old == null || !old.isObject()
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
                    for (int i = 0; i < news.size(); i++) {
                        merged.add(news.get(i).over(i < olds.size() ? olds.get(i) : null));
                    }
                    if (news.isEmpty()) {
                        merged.addAll(olds);
                    }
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
        // 값을 보내면서 없다고 하면 모호한 값이다. 재확인 항목을 저장할 열이 없어 확인된 값으로 남기지 않는다.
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
