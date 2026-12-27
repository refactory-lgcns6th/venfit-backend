package com.venfit.backend.purchase;

import static com.venfit.backend.purchase.PurchaseRequestDetails.slowest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.purchase.PurchaseRequestDetails.LineStage;
import com.venfit.backend.purchase.PurchaseRequestDetails.Stage;
import com.venfit.backend.purchase.PurchaseRequestDetails.Viewer;
import com.venfit.backend.temp.TempCommon;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class PurchaseRequestDetailsTests {

    static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
    static final UUID PR = UUID.fromString("10000000-0000-4000-8000-000000000001");
    static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");

    @Autowired PurchaseRequestDetails details;
    @Autowired JdbcClient jdbc;

    @AfterEach
    void restoreUser() {
        login("P20101", Role.BUYER);
    }

    @Test
    void requesterSeesOwnAndBuyerSeesAssigned() {
        login("M20101", Role.REQUESTER);
        assertThat(details.viewer(PR)).isEqualTo(new Viewer(true, false));
        login("P20101", Role.BUYER);
        assertThat(details.viewer(PR)).isEqualTo(new Viewer(false, true));

        jdbc.sql("UPDATE venfit.purchase_request SET requester_emp_no = 'P20101'").update();
        login("P20101", Role.BUYER, Role.REQUESTER);
        assertThat(details.viewer(PR)).isEqualTo(new Viewer(true, true));
    }

    @Test
    void othersGetTheSameAnswerAsMissing() {
        login("M20102", Role.REQUESTER);
        ApiException hidden = refused(PR);
        ApiException missing = refused(UUID.randomUUID());
        assertThat(hidden.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(missing.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(hidden).hasMessage(missing.getMessage());

        // 사번이 맞아도 그 자격의 역할이 없으면 보지 못한다.
        login("P20101", Role.REQUESTER);
        assertThat(refused(PR).code()).isEqualTo(ErrorCode.NOT_FOUND);
        login("M20101", Role.BUYER);
        assertThat(refused(PR).code()).isEqualTo(ErrorCode.NOT_FOUND);

        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = NULL").update();
        assertThat(refused(PR).code()).isEqualTo(ErrorCode.NOT_FOUND);

        login("P20101", Role.ADMIN, Role.OPERATOR);
        assertThat(refused(PR).code()).isEqualTo(ErrorCode.FORBIDDEN);

        login("P20101", Role.BUYER);
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET buyer_emp_no = 'P20101', tenant_id = gen_random_uuid()")
                .update();
        assertThat(refused(PR).code()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void stageFollowsWorkRecords() {
        assertThat(stage()).isNull();
        record("RECOMMEND_DONE");
        assertThat(stage()).isEqualTo(Stage.RECOMMEND);
        record("MAIL_SENT");
        assertThat(stage()).isEqualTo(Stage.RFQ);
        record("REPLY_RECEIVED");
        assertThat(stage()).isEqualTo(Stage.REPLY);
        record("COMPARISON_CREATED");
        assertThat(stage()).isEqualTo(Stage.COMPARE);
        // 비교 뒤의 협상 메일과 회신으로 단계가 뒤로 가지 않는다.
        record("MAIL_SENT");
        record("REPLY_RECEIVED");
        assertThat(stage()).isEqualTo(Stage.COMPARE);
    }

    @Test
    void transferCountsOnlyWhenEverySentVendorIsReceived() {
        record("COMPARISON_CREATED");
        UUID rfq =
                jdbc.sql(
                                "INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status) VALUES (?, ?, 'STANDARD', '{}', now(), 'P20101', 'OPEN') RETURNING rfq_id")
                        .params(TENANT, LINE)
                        .query(UUID.class)
                        .single();
        UUID first = transfer("PARTIAL");
        receipt(first, rfq, 1014, "RECEIVED");
        receipt(first, rfq, 1001, "UNKNOWN");
        assertThat(stage()).isEqualTo(Stage.COMPARE);

        status(first, "DONE");
        assertThat(stage()).isEqualTo(Stage.ERP_TRANSFER);

        // 추가 묶음은 보내기 전에는 단계를 바꾸지 않고, 보낸 뒤에는 접수가 끝날 때까지 기다린다.
        UUID added = transfer("APPROVAL_WAIT");
        assertThat(stage()).isEqualTo(Stage.ERP_TRANSFER);
        status(added, "EXECUTING");
        receipt(added, rfq, 1016, "PENDING");
        assertThat(stage()).isEqualTo(Stage.COMPARE);
        status(added, "DONE");
        assertThat(stage()).isEqualTo(Stage.ERP_TRANSFER);
    }

    @Test
    void linesAreSeparateAndRequestFollowsTheSlowest() {
        UUID second =
                jdbc.sql(
                                "INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status) VALUES (?, ?, 2, '둘째 행', 'REGISTERED') RETURNING purchase_request_line_id")
                        .params(TENANT, PR)
                        .query(UUID.class)
                        .single();
        record("MAIL_SENT");
        assertThat(details.lineStages(PR))
                .containsExactly(
                        new LineStage(LINE, 1, false, Stage.RFQ),
                        new LineStage(second, 2, false, null));
        assertThat(slowest(details.lineStages(PR))).isNull();

        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED' WHERE purchase_request_line_id = ?")
                .param(second)
                .update();
        assertThat(slowest(details.lineStages(PR))).isEqualTo(Stage.RFQ);
    }

    @Test
    void slowestOfClosedLinesUsesAll() {
        assertThat(
                        slowest(
                                List.of(
                                        new LineStage(LINE, 1, true, Stage.COMPARE),
                                        new LineStage(PR, 2, true, Stage.REPLY))))
                .isEqualTo(Stage.REPLY);
        assertThat(slowest(List.of())).isNull();
    }

    private static void login(String empNo, Role... roles) {
        TempCommon.user = new CurrentUser(empNo, Set.of(roles));
    }

    private ApiException refused(UUID purchaseRequestId) {
        var thrown = new ApiException[1];
        assertThatThrownBy(() -> details.viewer(purchaseRequestId))
                .isInstanceOfSatisfying(ApiException.class, e -> thrown[0] = e);
        return thrown[0];
    }

    private Stage stage() {
        return details.lineStages(PR).getFirst().stage();
    }

    private void record(String kind) {
        jdbc.sql(
                        "INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind) VALUES (?, ?, ?, ?, 'SYSTEM')")
                .params(TENANT, PR, LINE, kind)
                .update();
    }

    private UUID transfer(String status) {
        UUID draft =
                jdbc.sql(
                                "INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, status, current_version_no) VALUES (?, 'ERP_TRANSFER', ?, ?, 1) RETURNING draft_id")
                        .params(TENANT, LINE, status)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        "INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash) VALUES (?, ?, 1, '{}', 'h')")
                .params(TENANT, draft)
                .update();
        return draft;
    }

    private void status(UUID draftId, String status) {
        jdbc.sql("UPDATE venfit.draft SET status = ? WHERE draft_id = ?")
                .params(status, draftId)
                .update();
    }

    private void receipt(UUID draftId, UUID rfqId, long vendorId, String status) {
        jdbc.sql(
                        """
                        WITH v AS (INSERT INTO venfit.rfq_vendor (tenant_id, rfq_id, vendor_id, selected_by, selected_at, reply_deadline, status)
                                   VALUES (:tenant, :rfq, :vendor, 'P20101', now(), now(), 'QUOTED') RETURNING rfq_vendor_id),
                             m AS (INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, process_status)
                                   VALUES (:tenant, 'IN', 'IC', gen_random_uuid()::text, 'LINKED') RETURNING mail_message_id),
                             q AS (INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status, source_locations, field_status, status)
                                   SELECT :tenant, rfq_vendor_id, 1, 'ORIGINAL', mail_message_id, 'CONVERTED', '{}', '{}', 'REVIEWING' FROM v, m RETURNING quote_id),
                             e AS (INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, status, started_at)
                                   VALUES (:tenant, 'ERP_QUOTE_TRANSFER', 'DRAFT_VERSION', :draft, gen_random_uuid()::text, 'h', 'STARTED', now()) RETURNING execution_id)
                        INSERT INTO venfit.handoff_receipt (tenant_id, draft_version_id, rfq_vendor_id, quote_id, execution_id, status)
                        SELECT :tenant, dv.draft_version_id, v.rfq_vendor_id, q.quote_id, e.execution_id, :status
                        FROM v, q, e, venfit.draft_version dv WHERE dv.draft_id = :draft\
                        """)
                .param("tenant", TENANT)
                .param("rfq", rfqId)
                .param("vendor", vendorId)
                .param("draft", draftId)
                .param("status", status)
                .update();
    }
}
