package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.RfqApiTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;

/** U-010 초안 조회와 U-012 품목행 삭제. 제출과 겹치는 경우는 PrSubmissionTests가 본다. */
class PrDraftLinesTests extends RfqApiTest {

    private static final String PR =
            "/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001";
    private static final String SECOND = "10000000-0000-4000-8000-000000000012";

    @MockitoSpyBean Access access;

    /** 첫 행은 준비가 끝났고 둘째 행은 답을 기다린다. */
    @BeforeEach
    void twoLines() {
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request SET status = 'ANSWER_WAIT', request_key = NULL, erp_pr_no = NULL, registered_at = NULL, buyer_emp_no = NULL\
                        """)
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request_line SET line_status = 'READY', erp_line_ref = NULL, recommended_at = NULL, missing_fields = '{}',
                            requested_uom = 'BOX', conversion_evidence = '{"kind": "ERP_PACK"}', term_id = '20000000-0000-4000-8000-000000000001'\
                        """)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (purchase_request_line_id, tenant_id, purchase_request_id, line_no, raw_text, item_name, line_status, missing_fields)
                        SELECT ?::uuid, tenant_id, purchase_request_id, 2, '밸브도요', '밸브', 'NEEDS_ANSWER', '{specs,requestedQty}' FROM venfit.purchase_request\
                        """)
                .param(SECOND)
                .update();
        login("M20101", Role.REQUESTER);
    }

    @Test
    void showsRequestedAndErpQuantityInOneLine() {
        var draft = read(PR + "/draft");
        assertThat(draft.status()).isEqualTo(200);
        assertThat(draft.data().propertyNames())
                .containsExactlyInAnyOrder("purchaseRequestId", "versionNo", "status", "lines");
        assertThat(draft.data().path("versionNo").asInt()).isEqualTo(1);
        assertThat(draft.data().path("status").asString()).isEqualTo("ANSWER_WAIT");

        JsonNode first = draft.data().path("lines").get(0);
        assertThat(first.propertyNames())
                .containsExactlyInAnyOrder(
                        "purchaseRequestLineId",
                        "lineNo",
                        "rawText",
                        "itemName",
                        "specs",
                        "termId",
                        "erpItemCode",
                        "lineStatus",
                        "requestedQty",
                        "requestedUom",
                        "erpQty",
                        "erpUom",
                        "conversionEvidence",
                        "requestedDeliveryDate",
                        "missingFields",
                        "needsReconfirm");
        assertThat(first.path("requestedQty")).hasToString("\"2.000\"");
        assertThat(first.path("requestedUom").asString()).isEqualTo("BOX");
        assertThat(first.path("erpQty")).hasToString("\"2.000\"");
        assertThat(first.path("erpUom").asString()).isEqualTo("EA");
        assertThat(first.path("conversionEvidence").path("kind").asString()).isEqualTo("ERP_PACK");
        assertThat(first.path("requestedDeliveryDate").asString()).isEqualTo("2027-01-20");
        assertThat(first.path("termId").asString())
                .isEqualTo("20000000-0000-4000-8000-000000000001");

        JsonNode second = draft.data().path("lines").get(1);
        assertThat(second.path("termId").isNull()).isTrue();
        assertThat(second.path("rawText").asString()).isEqualTo("밸브도요");
        assertThat(second.path("missingFields")).hasToString("[\"specs\",\"requestedQty\"]");
        assertThat(second.path("needsReconfirm")).hasToString("[]");
    }

    /** 보류 사유는 보류 중인 행에만 있고, 풀린 뒤 남은 값은 보이지 않는다. */
    @Test
    void showsWhatToReconfirmAndWhyTheQuantityIsOnHold() {
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET hold_reason = 'UNIT_UNKNOWN', reconfirm_fields = '{requestedUom,erpItemCode}'")
                .update();
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET line_status = 'QTY_HOLD' WHERE line_no = 2")
                .update();
        var lines = read(PR + "/draft").data().path("lines");
        assertThat(lines.get(0).has("holdReason")).isFalse();
        assertThat(lines.get(1).path("holdReason").asString()).isEqualTo("UNIT_UNKNOWN");
        assertThat(lines.get(1).path("needsReconfirm"))
                .hasToString("[\"requestedUom\",\"erpItemCode\"]");
        assertThat(lines.get(1).path("missingFields")).hasToString("[\"specs\",\"requestedQty\"]");
    }

    /** 확인한 뒤 고친 버전에는 이전 확인 시각을 붙이지 않는다. */
    @Test
    void confirmedAtIsOnlyForTheConfirmedVersion() {
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET confirmed_version = 1, confirmed_at = '2027-01-02T03:04:05Z'")
                .update();
        assertThat(read(PR + "/draft").data().path("confirmedAt").asString())
                .startsWith("2027-01-02T03:04:05");
        assertThat(remove(SECOND, 1)).isEqualTo("200 2");
        assertThat(read(PR + "/draft").data().has("confirmedAt")).isFalse();
    }

    /** 버전을 읽고 품목행을 읽기 전에 다른 요청의 삭제가 커밋돼도 응답은 삭제 전의 것이다. */
    @Test
    void readShowsOneMomentEvenIfALineIsDeletedMeanwhile() {
        Thread reader = Thread.currentThread();
        var calls = new AtomicInteger();
        // 조회는 고객사 ID를 버전을 읽을 때와 품목행을 읽을 때 한 번씩 묻는다
        doAnswer(
                        call -> {
                            if (Thread.currentThread() == reader && calls.incrementAndGet() == 2) {
                                assertThat(
                                                CompletableFuture.supplyAsync(
                                                                () -> remove(SECOND, 1))
                                                        .join())
                                        .isEqualTo("200 2");
                            }
                            return call.callRealMethod();
                        })
                .when(access)
                .tenantId();
        var during = read(PR + "/draft").data();
        assertThat(count("purchase_request_line WHERE closed_at IS NOT NULL")).isEqualTo(1);
        assertThat(during.path("versionNo").asInt()).isEqualTo(1);
        assertThat(during.path("status").asString()).isEqualTo("ANSWER_WAIT");
        assertThat(during.path("lines").size()).isEqualTo(2);
    }

    @Test
    void onlyTheRequesterCanReadAndDelete() {
        String before = all();
        login("P20101", Role.BUYER);
        refused("403 FORBIDDEN");
        login("M20101", Role.BUYER, Role.ADMIN);
        refused("403 FORBIDDEN");
        login("M20102", Role.REQUESTER);
        refused("404 NOT_FOUND");
        assertThat(all()).isEqualTo(before);

        login("M20101", Role.REQUESTER);
        String missing = "/api/v1/purchase-requests/" + UUID.randomUUID();
        assertThat(answer(read(missing + "/draft"))).isEqualTo("404 NOT_FOUND");
        assertThat(remove(missing, LINE, "1")).isEqualTo("404 NOT_FOUND");

        jdbc.sql("UPDATE venfit.purchase_request SET tenant_id = gen_random_uuid()").update();
        refused("404 NOT_FOUND");
        assertThat(count("purchase_request_line WHERE closed_at IS NOT NULL")).isZero();
    }

    @Test
    void lineOfAnotherRequestIsNotFound() {
        String other =
                value(
                        """
                        WITH p AS (INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status)
                                   SELECT tenant_id, conversation_id, requester_emp_no, 'DRAFTING' FROM venfit.purchase_request RETURNING tenant_id, purchase_request_id)
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status)
                        SELECT tenant_id, purchase_request_id, 1, 'x', 'DRAFT' FROM p RETURNING purchase_request_line_id::text\
                        """);
        String before = all();
        assertThat(remove(other, 1)).isEqualTo("404 NOT_FOUND");
        assertThat(remove(UUID.randomUUID().toString(), 1)).isEqualTo("404 NOT_FOUND");
        // 버전이 오래됐거나 이미 등록했어도 대상이 없는 것이 먼저다
        assertThat(remove(other, 0)).isEqualTo("404 NOT_FOUND");
        assertThat(all()).isEqualTo(before);
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'REGISTERED' WHERE purchase_request_id = '10000000-0000-4000-8000-000000000001'")
                .update();
        assertThat(remove(other, 1)).isEqualTo("404 NOT_FOUND");
    }

    @Test
    void draftWithoutLinesIsNotFound() {
        String empty =
                value(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status)
                        SELECT tenant_id, conversation_id, requester_emp_no, 'DRAFTING' FROM venfit.purchase_request RETURNING purchase_request_id::text\
                        """);
        assertThat(answer(read("/api/v1/purchase-requests/" + empty + "/draft")))
                .isEqualTo("404 NOT_FOUND");
    }

    @Test
    void readyLineLeftToReconfirmStillNeedsAnAnswer() {
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET reconfirm_fields = '{erpItemCode}' WHERE line_no = 1")
                .update();
        assertThat(remove(SECOND, 1)).isEqualTo("200 2");
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("ANSWER_WAIT");
    }

    /** 답을 기다리던 행을 지우면 그 행의 미확인 규격 기록도 버리고, 남은 행만으로 확인을 기다린다. */
    @Test
    void deletedLineLeavesTheDraftAndTheSubmission() {
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET missing_fields = '{requestedQty}', reconfirm_fields = '{specs}' WHERE line_no = 2")
                .update();
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET resume_point = jsonb_build_object('other', 1, 'unconfirmedSpecs', jsonb_build_object(?, '{\"재질\": [\"value\"]}'::jsonb))")
                .param(SECOND)
                .update();
        String kept = row(LINE);
        assertThat(remove(SECOND, 1)).isEqualTo("200 2");
        assertThat(row(LINE)).isEqualTo(kept);
        assertThat(value("SELECT resume_point::text FROM venfit.purchase_request"))
                .isEqualTo("{\"other\": 1}");
        assertThat(
                        count(
                                "purchase_request_line WHERE closed_reason = 'LINE_DELETED' AND closed_at IS NOT NULL AND line_no = 2 AND raw_text = '밸브도요'"))
                .isEqualTo(1);
        var draft = read(PR + "/draft").data();
        assertThat(draft.path("status").asString()).isEqualTo("CONFIRM_WAIT");
        assertThat(draft.path("versionNo").asInt()).isEqualTo(2);
        assertThat(draft.path("lines").size()).isEqualTo(1);
        assertThat(remove(SECOND, 2)).isEqualTo("404 NOT_FOUND");

        assertThat(write(PR + "/submit", key(), Map.of("confirmedVersionNo", 2)).status())
                .isEqualTo(202);
        String sent =
                ADAPTER.calls.stream()
                        .filter(c -> c.method().equals("POST"))
                        .findFirst()
                        .orElseThrow()
                        .body();
        assertThat(json.readTree(sent).path("lines").size()).isEqualTo(1);
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("REGISTERED");
    }

    @Test
    void remainingLineKeepsItsNumberAndStillNeedsAnAnswer() {
        String kept = row(SECOND);
        assertThat(remove(LINE, 1)).isEqualTo("200 2");
        assertThat(row(SECOND)).isEqualTo(kept);
        var draft = read(PR + "/draft").data();
        assertThat(draft.path("status").asString()).isEqualTo("ANSWER_WAIT");
        assertThat(draft.path("lines").get(0).path("lineNo").asInt()).isEqualTo(2);
    }

    @Test
    void staleVersionAndLastLineChangeNothing() {
        String before = all();
        for (String ifMatch : List.of("0", "2", "x")) {
            assertThat(remove(PR, SECOND, ifMatch)).isEqualTo("409 VERSION_MISMATCH");
        }
        assertThat(all()).isEqualTo(before);

        assertThat(remove(PR, SECOND, "\"1\"")).isEqualTo("200 2");
        before = all();
        assertThat(remove(LINE, 1)).isEqualTo("409 VERSION_MISMATCH");
        assertThat(remove(LINE, 2)).isEqualTo("409 LAST_LINE");
        assertThat(all()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "SUBMITTING",
                "RESULT_WAIT",
                "CORRECTION_WAIT",
                "REGISTERED",
                "CANCELLED",
                "DELETED"
            })
    void submittedOrEndedRequestKeepsItsLines(String status) {
        jdbc.sql("UPDATE venfit.purchase_request SET status = ?").param(status).update();
        String before = all();
        assertThat(remove(SECOND, 1)).isEqualTo("409 DRAFT_NOT_EDITABLE");
        assertThat(all()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"REJECTED, 200 2", "NOT_PROCESSED, 200 2", "UNKNOWN, 409 DRAFT_NOT_EDITABLE"})
    void refusedSubmissionCanLoseALine(String result, String answer) {
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'CORRECTION_WAIT', request_key = 'k1'")
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, actor, started_at, status)
                        SELECT tenant_id, 'ERP_PR_CREATE', 'PURCHASE_REQUEST', purchase_request_id, 'k1', 'h', 'M20101', now(), ? FROM venfit.purchase_request\
                        """)
                .param(result)
                .update();
        assertThat(remove(SECOND, 1)).isEqualTo(answer);
    }

    /** 서로 다른 행을 지워도 같은 버전이면 한 건만 반영돼 초안이 비지 않는다. */
    @Test
    void onlyOneOfTheDeletesAtTheSameTimeIsKept() {
        var deletes =
                Stream.of(LINE, SECOND, LINE, SECOND)
                        .map(id -> CompletableFuture.supplyAsync(() -> remove(id, 1)))
                        .toList();
        assertThat(deletes.stream().map(CompletableFuture::join))
                .containsExactlyInAnyOrder(
                        "200 2",
                        "409 VERSION_MISMATCH",
                        "409 VERSION_MISMATCH",
                        "409 VERSION_MISMATCH");
        assertThat(count("purchase_request_line WHERE closed_at IS NULL")).isEqualTo(1);
    }

    private void refused(String answer) {
        assertThat(answer(read(PR + "/draft"))).isEqualTo(answer);
        assertThat(remove(SECOND, 1)).isEqualTo(answer);
    }

    private String remove(String line, int version) {
        return remove(PR, line, Integer.toString(version));
    }

    private String remove(String request, String line, String ifMatch) {
        return answer(call(delete(request + "/lines/" + line).header("If-Match", ifMatch)));
    }

    /** 상태 코드와, 성공했으면 버전 아니면 오류 코드. */
    private static String answer(Reply reply) {
        return reply.status()
                + " "
                + (reply.status() == 200
                        ? reply.data().path("versionNo").asString()
                        : reply.code());
    }

    private String row(String line) {
        return value(
                "SELECT l::text FROM venfit.purchase_request_line l WHERE purchase_request_line_id = '"
                        + line
                        + "'");
    }

    private String all() {
        return value(
                """
                SELECT (SELECT string_agg(p::text, ';' ORDER BY p.purchase_request_id) FROM venfit.purchase_request p)
                    || (SELECT string_agg(l::text, ';' ORDER BY l.purchase_request_line_id) FROM venfit.purchase_request_line l)\
                """);
    }
}
