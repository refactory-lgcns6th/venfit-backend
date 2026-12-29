package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/** 구매요청 업무 기록(U-023). */
class AuditTrailTests extends RfqApiTest {

    private static final String REQUEST = "10000000-0000-4000-8000-000000000001";
    private static final String OTHER_LINE = "10000000-0000-4000-8000-000000000012";
    private static final String PATH = "/api/v1/purchase-requests/" + REQUEST + "/audit-trail";

    /** 견적요청부터 발송까지의 기록이 최신순으로 나오고, 저장된 요청 키와 해시는 나오지 않는다. */
    @Test
    void showsTheWorkFromTheRequestToTheMail() {
        assertThat(approve(draft(), key()).status()).isEqualTo(202);
        var entries = trail("").data();
        assertThat(kinds(entries))
                .containsSubsequence(
                        "MAIL_SENT", "APPROVED", "DRAFT_CREATED", "RFQ_TARGET_CONFIRMED");
        assertThat(entries)
                .allSatisfy(e -> {
                    assertThat(e.path("createdAt").isString()).isTrue();
                    assertThat(e.path("actorKind").isString()).isTrue();
                    assertThat(e.path("targetId").isString()).isTrue();
                });
        var confirmed = trail("?kind=RFQ_TARGET_CONFIRMED").data();
        assertThat(confirmed).hasSize(1);
        assertThat(confirmed.get(0).path("actor").asString()).isEqualTo("P20101");
        assertThat(confirmed.get(0).path("detail").path("vendor_ids").get(0).asInt())
                .isEqualTo(1014);
        assertThat(count("work_record WHERE detail ->> 'request_key' IS NOT NULL")).isPositive();
        assertThat(entries.toString()).doesNotContain("request_key", "request_hash", "비밀본문");
    }

    @Test
    void pagesWithoutGapsOrRepeats() {
        for (int i = 0; i < 5; i++) {
            record(LINE, "STATUS_CHANGED", "{\"version_no\": " + i + "}");
        }
        var seen = new ArrayList<Integer>();
        String cursor = "";
        do {
            var page = trail("?limit=2" + cursor);
            page.data().forEach(e -> seen.add(e.path("detail").path("version_no").asInt()));
            var next = page.body().path("meta").path("nextCursor");
            cursor = next.isNull() ? null : "&cursor=" + next.asString();
        } while (cursor != null);
        assertThat(seen).containsExactly(4, 3, 2, 1, 0);
    }

    /** 품목코드가 같아도 다른 품목행의 기록은 섞지 않고, 구매요청 전체의 기록은 함께 준다. */
    @Test
    void keepsLinesApart() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (purchase_request_line_id, tenant_id, purchase_request_id, line_no, raw_text, item_name, erp_item_code, requested_qty, requested_uom, line_status, erp_line_ref)
                        SELECT ?::uuid, tenant_id, purchase_request_id, 2, raw_text, item_name, erp_item_code, requested_qty, requested_uom, line_status, '00002' FROM venfit.purchase_request_line
                        """)
                .param(OTHER_LINE)
                .update();
        record(LINE, "HOLD", "{\"reason\": \"10행\"}");
        record(OTHER_LINE, "HOLD", "{\"reason\": \"20행\"}");
        record(null, "HOLD", "{\"reason\": \"전체\"}");
        assertThat(reasons("")).containsExactly("전체", "20행", "10행");
        var entries = trail("").data();
        assertThat(entries.get(0).has("purchaseRequestLineId")).isFalse();
        assertThat(entries.get(1).path("purchaseRequestLineId").asString()).isEqualTo(OTHER_LINE);
        assertThat(entries.get(2).path("purchaseRequestLineId").asString()).isEqualTo(LINE);
        assertThat(reasons("?purchaseRequestLineId=" + LINE)).containsExactly("전체", "10행");
        assertThat(reasons("?purchaseRequestLineId=" + OTHER_LINE)).containsExactly("전체", "20행");
    }

    @Test
    void tellsWhetherTheLineOrTheWholeRequestWasHeld() {
        record(LINE, "HOLD", "{\"reason\": \"x\"}");
        record(null, "HOLD", "{\"reason\": \"x\"}");
        var entries = trail("?kind=HOLD&purchaseRequestLineId=" + LINE).data();
        assertThat(
                        entries.valueStream()
                                .map(e ->
                                        e.path("targetType").asString()
                                                + "/"
                                                + e.path("targetId").asString()))
                .containsExactly("PURCHASE_REQUEST/" + REQUEST, "PURCHASE_REQUEST_LINE/" + LINE);
    }

    @Test
    void leavesOutDetailsThatAreNotListed() {
        record(LINE, "STATUS_CHANGED", "{\"reason\": \"x\", \"unit_price\": 196000}");
        record(LINE, "STATUS_CHANGED", "{\"unit_price\": 196000}");
        record(LINE, "STATUS_CHANGED", null);
        var entries = trail("").data();
        assertThat(entries.get(0).has("detail")).isFalse();
        assertThat(entries.get(1).has("detail")).isFalse();
        assertThat(entries.get(2).path("detail").toString()).isEqualTo("{\"reason\":\"x\"}");
    }

    @Test
    void onlyTheBuyerInChargeAndAdministratorsCanRead() {
        login("P30101", Role.BUYER);
        assertThat(trail("").status()).isEqualTo(404);
        login("M20101", Role.REQUESTER);
        assertThat(trail("").status()).isEqualTo(403);
        for (Role role : List.of(Role.ADMIN, Role.OPERATOR)) {
            login("A00001", role);
            assertThat(trail("").status()).isEqualTo(200);
        }
        login("P20101", Role.BUYER);
        assertThat(trail("?purchaseRequestLineId=" + OTHER_LINE).status()).isEqualTo(404);
        for (String query : List.of("?kind=CONFIG_CHANGED", "?limit=0", "?cursor=x")) {
            assertThat(trail(query).status()).as(query).isEqualTo(400);
        }
    }

    /** 관리자와 운영자도 다른 고객사의 구매요청은 볼 수 없다. */
    @Test
    void anotherTenantsRequestIsNotFound() {
        var other =
                jdbc.sql(
                                """
                                WITH ids AS (SELECT gen_random_uuid() AS tenant_id, gen_random_uuid() AS conversation_id),
                                c AS (INSERT INTO venfit.conversation (conversation_id, tenant_id, emp_no, channel, status)
                                    SELECT conversation_id, tenant_id, 'M20101', 'REQUESTER', 'OPEN' FROM ids)
                                INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key)
                                SELECT tenant_id, conversation_id, 'M20101', 'P20101', 'DRAFTING', 'other-tenant' FROM ids RETURNING purchase_request_id
                                """)
                        .query(UUID.class)
                        .single();
        for (Role role : List.of(Role.BUYER, Role.ADMIN, Role.OPERATOR)) {
            login("P20101", role);
            assertThat(
                            call(MockMvcRequestBuilders.get(
                                            PATH.replace(REQUEST, other.toString())))
                                    .status())
                    .as(role.name())
                    .isEqualTo(404);
        }
    }

    private Reply trail(String query) {
        return call(MockMvcRequestBuilders.get(PATH + query));
    }

    private static List<String> kinds(JsonNode entries) {
        return entries.valueStream().map(e -> e.path("kind").asString()).toList();
    }

    private List<String> reasons(String query) {
        return trail(query)
                .data()
                .valueStream()
                .map(e -> e.path("detail").path("reason").asString())
                .toList();
    }

    private void record(String lineId, String kind, String detail) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind, actor, detail)
                        SELECT tenant_id, purchase_request_id, ?::uuid, ?, 'USER', 'P20101', ?::jsonb FROM venfit.purchase_request
                        """)
                .params(lineId, kind, detail)
                .update();
    }

    /** T-26. 단계와 보류를 함께 주고, 기록은 U-023과 같은 것을 같은 순서로 준다. */
    @Test
    void agentReadsTheLineWithItsStageAndHold() {
        String path = "/tools/v1/purchase-request-lines/" + LINE + "/work-records";
        jdbc.sql("DELETE FROM venfit.work_record").update();
        assertThat(read(path).data().path("stage").isNull()).isTrue();
        assertThat(approve(draft(), key()).status()).isEqualTo(202);
        assertThat(read(path).data().path("onHold").asBoolean(true)).isFalse();
        record(null, "HOLD", "{\"reason\": \"전체\", \"unit_price\": 196000}");
        var data = read(path).data();
        assertThat(data.path("stage").asString()).isEqualTo("RFQ");
        assertThat(data.path("onHold").asBoolean()).isTrue();
        assertThat(kinds(data.path("records"))).isEqualTo(kinds(trail("").data()));
        assertThat(data.path("records").get(0).path("detail").toString())
                .isEqualTo("{\"reason\":\"전체\"}");
        assertThat(data.toString()).doesNotContain("request_key", "request_hash", "비밀본문");

        var first = read(path + "?limit=1");
        String cursor = first.body().path("meta").path("nextCursor").asString();
        assertThat(read(path + "?limit=1&cursor=" + cursor).data().path("records").get(0))
                .isEqualTo(data.path("records").get(1));
        assertThat(read(path + "?kind=HOLD").data().path("records")).hasSize(1);
        assertThat(read(path + "?kind=X").code()).isEqualTo("INVALID_QUERY");
        toolLine = OTHER_LINE;
        assertThat(read(path).status()).isEqualTo(404);
    }
}
