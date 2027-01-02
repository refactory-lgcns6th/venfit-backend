package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.purchase.Approvals.Approval;
import com.venfit.backend.purchase.PurchaseRequestDetails.Filter;
import com.venfit.backend.purchase.PurchaseRequestDetails.Line;
import com.venfit.backend.purchase.PurchaseRequestDetails.NextAction;
import com.venfit.backend.purchase.PurchaseRequestDetails.Stage;
import com.venfit.backend.purchase.PurchaseRequestDetails.Summary;
import com.venfit.backend.purchase.PurchaseRequestDetails.Viewer;
import com.venfit.backend.temp.TempCommon;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class PurchaseRequestDetailsTests {

    static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
    static final UUID PR = UUID.fromString("10000000-0000-4000-8000-000000000001");
    static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");

    @Autowired PurchaseRequestDetails details;
    @Autowired PrSubmissions submissions;
    @Autowired Approvals approvals;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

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
        UUID rfq = rfq();
        UUID first = transfer("PARTIAL");
        receipt(first, rfq, 1014, "RECEIVED");
        receipt(first, rfq, 1001, "UNKNOWN");
        assertThat(stage()).isEqualTo(Stage.COMPARE);

        received(first);
        status(first, "DONE");
        assertThat(stage()).isEqualTo(Stage.ERP_TRANSFER);

        // 추가 묶음은 보내기 전에는 단계를 바꾸지 않고, 보낸 뒤에는 접수가 끝날 때까지 기다린다.
        UUID added = transfer("APPROVAL_WAIT");
        assertThat(stage()).isEqualTo(Stage.ERP_TRANSFER);
        status(added, "EXECUTING");
        receipt(added, rfq, 1016, "PENDING");
        assertThat(stage()).isEqualTo(Stage.COMPARE);
        received(added);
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
        assertThat(lines()).extracting(Line::stage).containsExactly(Stage.RFQ, null);
        assertThat(details.lines(PR).stage()).isNull();

        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED' WHERE purchase_request_line_id = ?")
                .param(second)
                .update();
        assertThat(details.lines(PR).stage()).isEqualTo(Stage.RFQ);
    }

    @Test
    void closedLinesAloneStillHaveAStage() {
        record("MAIL_SENT");
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'PR_DELETED'")
                .update();
        assertThat(details.lines(PR).stage()).isEqualTo(Stage.RFQ);
        UUID empty = request("M20101", "P20101", "PR-EMPTY", "2026-12-01T00:00:00Z");
        assertThat(details.lines(empty).stage()).isNull();
    }

    @Test
    void holdRemainsUntilBothScopesResume() {
        assertThat(onHold()).isFalse();
        record("HOLD");
        assertThat(onHold()).isTrue();
        record("HOLD", null);
        record("RESUME");
        assertThat(onHold()).isTrue();
        record("RESUME", null);
        assertThat(onHold()).isFalse();
        record("HOLD", null);
        assertThat(onHold()).isTrue();
    }

    @Test
    void requesterDetailHasOnlyTheRequesterFields() {
        login("M20101", Role.REQUESTER);
        record("RECOMMEND_DONE");
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET conversion_evidence = '{\"kind\": \"ERP_PACK\"}'")
                .update();
        var body = json.valueToTree(details.requesterDetail(PR, "APPROVED"));
        assertThat(body.propertyNames())
                .containsExactlyInAnyOrder(
                        "erpPrNo", "status", "erpDocStatus", "stage", "lines", "asOf");
        assertThat(body.path("erpPrNo").asString()).isEqualTo("0010001046");
        assertThat(body.path("status").asString()).isEqualTo("REGISTERED");
        assertThat(body.path("erpDocStatus").asString()).isEqualTo("APPROVED");
        assertThat(body.path("stage").asString()).isEqualTo("RECOMMEND");
        assertThat(body.path("lines").path(0).path("stage")).isEqualTo(body.path("stage"));
        assertThat(body.path("asOf").asString()).endsWith("Z");
        var line = body.path("lines").path(0);
        assertThat(line.propertyNames())
                .containsExactlyInAnyOrder(
                        "lineNo",
                        "itemName",
                        "specs",
                        "requestedQty",
                        "requestedUom",
                        "erpQty",
                        "erpUom",
                        "conversionEvidence",
                        "requestedDeliveryDate",
                        "stage",
                        "onHold");
        assertThat(line.path("requestedQty").asString()).isEqualTo("2.000");
        assertThat(line.path("requestedDeliveryDate").asString()).isEqualTo("2027-01-20");
        assertThat(line.path("specs").path(0).path("name").asString()).isEqualTo("규격");
        assertThat(line.path("conversionEvidence").path("kind").asString()).isEqualTo("ERP_PACK");

        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = '2026-12-28T00:00:00Z', closed_reason = 'LINE_DELETED'")
                .update();
        var closed = json.valueToTree(details.requesterDetail(PR, null)).path("lines").path(0);
        assertThat(closed.path("closedReason").asString()).isEqualTo("LINE_DELETED");
        assertThat(closed.path("closedAt").asString()).isEqualTo("2026-12-28T00:00:00Z");
    }

    @Test
    void buyerDetailShowsEachLinesProgress() {
        jdbc.sql("UPDATE venfit.purchase_request SET erp_scope = 'IC'").update();
        jdbc.sql(
                        "INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status) VALUES (?, ?, 2, '둘째 행', 'REGISTERED')")
                .params(TENANT, PR)
                .update();
        UUID rfq = rfq();
        UUID done = transfer("DONE");
        receipt(done, rfq, 1014, "RECEIVED");
        receipt(done, rfq, 1001, "RECEIVED");
        received(done);
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'DECLINED' WHERE vendor_id = 1001")
                .update();
        // 비교표와 최종 검토판은 판 번호를 함께 쓴다.
        jdbc.sql(
                        """
                        INSERT INTO venfit.quote_comparison (tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom, assumed_order_date, calendar_key, status)
                        SELECT ?, ?, n, kind, 2, 'EA', '2026-12-25', 'KR_DEFAULT:v1', 'READY'
                        FROM (VALUES (1, 'COMPARISON'), (2, 'COMPARISON'), (3, 'FINAL_REVIEW')) c(n, kind)\
                        """)
                .params(TENANT, LINE)
                .update();
        // 추가 조건으로 다시 돌린 추천이 최신이다.
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria, created_at)
                        VALUES (?, ?, 'ADDED_CONDITION', 'again', 'RANKING', '{}', now() + interval '1 second')\
                        """)
                .params(TENANT, LINE)
                .update();

        var body = json.valueToTree(details.buyerDetail(PR, "APPROVED"));
        assertThat(body.propertyNames())
                .containsExactlyInAnyOrder(
                        "purchaseRequestId",
                        "erpPrNo",
                        "status",
                        "erpScope",
                        "erpDocStatus",
                        "lines",
                        "nextActions",
                        "asOf");
        assertThat(body.path("erpScope").asString()).isEqualTo("IC");
        var line = body.path("lines").path(0);
        assertThat(line.propertyNames())
                .containsExactlyInAnyOrder(
                        "purchaseRequestLineId",
                        "erpLineRef",
                        "lineNo",
                        "erpItemCode",
                        "itemName",
                        "specs",
                        "requestedQty",
                        "requestedUom",
                        "erpQty",
                        "erpUom",
                        "conversionEvidence",
                        "requestedDeliveryDate",
                        "lineStatus",
                        "stage",
                        "onHold",
                        "evalRunStatus",
                        "rfqVendorStatuses",
                        "latestComparisonVersionNo",
                        "erpTransferStatus");
        assertThat(line.path("erpLineRef").asString()).isEqualTo("00001");
        assertThat(line.path("erpItemCode").asString()).isEqualTo("MAT-100110");
        assertThat(line.path("lineStatus").asString()).isEqualTo("REGISTERED");
        assertThat(line.path("evalRunStatus").asString()).isEqualTo("RANKING");
        var vendors = line.path("rfqVendorStatuses");
        assertThat(vendors.size()).isEqualTo(2);
        assertThat(vendors.path(0).propertyNames())
                .containsExactlyInAnyOrder("rfqVendorId", "vendorId", "vendorName", "status");
        assertThat(vendors.path(0).path("rfqVendorId").asString())
                .isEqualTo(vendor(1014).toString());
        assertThat(vendors.path(0).path("vendorId").asLong()).isEqualTo(1014);
        assertThat(vendors.path(0).path("vendorName").asString()).isEqualTo("유니진공");
        assertThat(vendors.path(0).path("status").asString()).isEqualTo("QUOTED");
        assertThat(vendors.path(1).path("status").asString()).isEqualTo("DECLINED");
        assertThat(line.path("latestComparisonVersionNo").asInt()).isEqualTo(2);
        assertThat(line.path("erpTransferStatus").asString()).isEqualTo("DONE");

        // 첫 행의 진행이 둘째 행에 섞이지 않는다.
        var second = body.path("lines").path(1);
        assertThat(second.path("evalRunStatus").isNull()).isTrue();
        assertThat(second.path("rfqVendorStatuses").toString()).isEqualTo("[]");
        assertThat(second.has("latestComparisonVersionNo")).isFalse();
        assertThat(second.has("erpTransferStatus")).isFalse();

        transfer("APPROVAL_WAIT");
        assertThat(details.lines(PR).lines().getFirst().erpTransferStatus())
                .isEqualTo("APPROVAL_WAIT");
    }

    @Test
    void rfqTargetsAreChosenUntilConfirmed() {
        assertThat(actions()).containsExactly(action("SELECT_RFQ_TARGET", LINE));
        UUID rfq = rfq();
        UUID vendor = rfqVendor(rfq, 1014, "SELECTED");
        assertThat(actions()).containsExactly(action("SELECT_RFQ_TARGET", LINE));
        jdbc.sql("UPDATE venfit.rfq_vendor SET sent_at = now() WHERE rfq_vendor_id = ?")
                .param(vendor)
                .update();
        assertThat(actions()).isEmpty();
        // 확정한 업체를 모두 해제하면 다시 골라야 한다.
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'REMOVED'").update();
        assertThat(actions()).containsExactly(action("SELECT_RFQ_TARGET", LINE));

        jdbc.sql("DELETE FROM venfit.rfq_vendor").update();
        jdbc.sql("UPDATE venfit.eval_candidate SET shown_round = NULL").update();
        assertThat(actions()).isEmpty();
    }

    @Test
    void eachMailDraftWaitingForApprovalIsAnAction() {
        UUID rfq = rfq();
        UUID first = rfqVendor(rfq, 1014, "REPLY_WAIT");
        UUID second = rfqVendor(rfq, 1001, "SELECTED");
        sent(first);
        UUID reminder = draft("REMINDER_MAIL", first, "APPROVAL_WAIT");
        UUID request = draft("RFQ_MAIL", second, "APPROVAL_WAIT");
        draft("REINQUIRY_MAIL", first, "WRITING");
        assertThat(actions())
                .containsExactlyInAnyOrder(
                        action("APPROVE_MAIL", reminder), action("APPROVE_MAIL", request));

        // 이 업체의 것일 수 있는 회신을 연결하기 전에는 독촉하지 않는다.
        jdbc.sql(
                        """
                        INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, process_status, candidate_bindings)
                        VALUES (?, 'IN', 'IC', 'unlinked', 'LINK_WAIT', jsonb_build_array(jsonb_build_object('rfqVendorId', ?::text)))\
                        """)
                .params(TENANT, first.toString())
                .update();
        assertThat(actions()).containsExactly(action("APPROVE_MAIL", request));
        jdbc.sql("DELETE FROM venfit.mail_message").update();
        assertThat(actions()).hasSize(2);

        // 회신이 오면 독촉은 보낼 수 없고, 결과를 모르는 메일은 다시 승인하지 못한다.
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'QUOTE_REVIEW' WHERE rfq_vendor_id = ?")
                .param(first)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, status, started_at)
                        VALUES (?, 'MAIL_SEND', 'DRAFT_VERSION', ?, 'unknown', 'h', 'UNKNOWN', now())\
                        """)
                .params(TENANT, version(request))
                .update();
        assertThat(actions()).isEmpty();
    }

    @Test
    void onlyTheLatestNegotiationTargetIsApproved() {
        UUID vendor = rfqVendor(rfq(), 1014, "NEGOTIATING");
        sent(vendor);
        UUID target = draft("NEGO_TARGET", vendor, "APPROVAL_WAIT");
        jdbc.sql(
                        "INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash) VALUES (?, ?, 2, '{}', 'h2')")
                .params(TENANT, target)
                .update();
        jdbc.sql("UPDATE venfit.draft SET current_version_no = 2").update();
        assertThat(actions())
                .containsExactly(action("APPROVE_NEGOTIATION_TARGET", version(target)));

        status(target, "CONDITION_WAIT");
        assertThat(actions()).isEmpty();
        status(target, "APPROVAL_WAIT");
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'QUOTED'").update();
        assertThat(actions()).isEmpty();
    }

    @Test
    void firstTransferIsApprovedWithTheSelection() {
        UUID vendor = rfqVendor(rfq(), 1014, "QUOTED");
        sent(vendor);
        UUID review = review(vendor, quote(vendor, 1), 1);
        assertThat(actions()).isEmpty();
        UUID bundle = transfer("APPROVAL_WAIT");
        assertThat(actions()).isEmpty();
        linkReview(bundle, review);
        assertThat(actions()).containsExactly(action("SELECT_VENDOR", LINE));
        assertThat(details.lines(PR).lines().getFirst().selection()).isNull();

        jdbc.sql("UPDATE venfit.quote_comparison_row SET meets_required = false").update();
        assertThat(actions()).isEmpty();

        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = (SELECT quote_id FROM venfit.quote),
                               selection_reason = '납기', selected_by = 'P20101', selected_at = now()\
                        """)
                .param(vendor)
                .update();
        status(bundle, "EXECUTING");
        // 선정한 뒤에는 업체를 고르기 위한 메일을 더 보내지 않는다.
        draft("REINQUIRY_MAIL", vendor, "APPROVAL_WAIT");
        assertThat(actions()).isEmpty();
        assertThat(details.lines(PR).lines().getFirst().selection())
                .isEqualTo(new PurchaseRequestDetails.Selection(vendor, 1014, "유니진공"));

        status(bundle, "CORRECTION_WAIT");
        assertThat(actions()).isEmpty();
        // 보낼 견적이 없는 묶음은 승인할 수 없다.
        status(bundle, "APPROVAL_WAIT");
        assertThat(actions()).isEmpty();
        jdbc.sql("UPDATE venfit.draft_version SET content = '{\"quotes\": []}' WHERE draft_id = ?")
                .param(bundle)
                .update();
        assertThat(actions()).isEmpty();
        jdbc.sql(
                        "UPDATE venfit.draft_version SET content = '{\"quotes\": [{}]}' WHERE draft_id = ?")
                .param(bundle)
                .update();
        assertThat(actions()).containsExactly(action("APPROVE_ERP_TRANSFER", bundle));
    }

    @Test
    void selectingVendorRequiresTheActiveQuoteInTheReview() {
        UUID vendor = rfqVendor(rfq(), 1014, "QUOTED");
        sent(vendor);
        UUID review = review(vendor, quote(vendor, 1), 1);
        UUID bundle = transfer("WRITING");
        linkReview(bundle, review);
        assertThat(actions()).containsExactly(action("SELECT_VENDOR", LINE));

        jdbc.sql(
                        "UPDATE venfit.quote SET is_latest = false, status = 'SUPERSEDED' WHERE rfq_vendor_id = ?")
                .param(vendor)
                .update();
        UUID newQuote = quote(vendor, 2);
        assertThat(actions()).isEmpty();

        linkReview(bundle, review(vendor, newQuote, 2));
        assertThat(actions()).containsExactly(action("SELECT_VENDOR", LINE));
    }

    @Test
    void selectingVendorRequiresTheReviewedQuoteContent() {
        UUID vendor = rfqVendor(rfq(), 1014, "QUOTED");
        sent(vendor);
        UUID quote = quote(vendor, 1);
        UUID review = review(vendor, quote, 1);
        UUID bundle = transfer("WRITING");
        linkReview(bundle, review);
        assertThat(actions()).containsExactly(action("SELECT_VENDOR", LINE));

        jdbc.sql(
                        """
                        UPDATE venfit.quote SET unit_price = 12,
                            updated_at = (SELECT created_at FROM venfit.quote_comparison WHERE quote_comparison_id = ?)
                        WHERE quote_id = ?\
                        """)
                .params(review, quote)
                .update();
        assertThat(actions()).isEmpty();

        linkReview(bundle, review(vendor, quote, 2));
        assertThat(actions()).containsExactly(action("SELECT_VENDOR", LINE));
    }

    @Test
    void heldLinesHaveNoActionAndClosedLinesOnlyNotices() {
        UUID vendor = rfqVendor(rfq(), 1014, "SELECTED");
        UUID request = draft("RFQ_MAIL", vendor, "APPROVAL_WAIT");
        UUID notice = draft("NOTICE_MAIL", vendor, "APPROVAL_WAIT");
        assertThat(actions())
                .containsExactlyInAnyOrder(
                        action("SELECT_RFQ_TARGET", LINE),
                        action("APPROVE_MAIL", request),
                        action("APPROVE_MAIL", notice));
        record("HOLD", null);
        assertThat(actions()).isEmpty();
        record("RESUME", null);
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED'")
                .update();
        assertThat(actions()).containsExactly(action("APPROVE_MAIL", notice));
        record("HOLD", null);
        assertThat(actions()).containsExactly(action("APPROVE_MAIL", notice));
        assertThat(waiting()).extracting(Approval::draftId).containsExactly(notice);
    }

    @Test
    void approvalsComeByDueDateAndPageWithoutGaps() {
        UUID rfq = rfq();
        UUID later = rfqVendor(rfq, 1014, "SELECTED");
        UUID sooner = rfqVendor(rfq, 1001, "SELECTED");
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = now() - interval '1 day' WHERE rfq_vendor_id = ?")
                .param(sooner)
                .update();
        UUID reinquiry = draft("REINQUIRY_MAIL", later, "APPROVAL_WAIT");
        UUID second = draft("RFQ_MAIL", later, "APPROVAL_WAIT");
        UUID first = draft("RFQ_MAIL", sooner, "APPROVAL_WAIT");
        UUID notice = draft("NOTICE_MAIL", sooner, "APPROVAL_WAIT");
        List<UUID> order = List.of(first, second, reinquiry, notice);
        assertThat(waiting()).extracting(Approval::draftId).containsExactlyElementsOf(order);

        var paged = new ArrayList<UUID>();
        String cursor = null;
        do {
            var page = approvals.list(null, cursor, 1);
            paged.add(page.data().getFirst().draftId());
            cursor = page.meta().nextCursor();
        } while (cursor != null);
        assertThat(paged).containsExactlyElementsOf(order);

        var mail = waiting().getFirst();
        assertThat(mail.vendorId()).isEqualTo(1001);
        assertThat(mail.vendorName()).isNotBlank();
        assertThat(mail.versionNo()).isEqualTo(1);
        assertThat(mail.payloadHash()).isEqualTo("h");
        assertThat(mail.dueAt()).isBefore(Instant.now());
        assertThat(waiting().getLast().dueAt()).isNull();
        assertThat(approvals.list(Approvals.Type.NOTICE_MAIL, null, null).data())
                .extracting(Approval::draftId)
                .containsExactly(notice);

        // 쪽을 넘기는 사이 커서로 쓴 항목의 기한이 늘어나도(U-063) 뒤 항목이 빠지지 않는다.
        cursor = approvals.list(null, null, 1).meta().nextCursor();
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = now() + interval '1 year' WHERE rfq_vendor_id = ?")
                .param(sooner)
                .update();
        assertThat(approvals.list(null, cursor, null).data())
                .extracting(Approval::draftId)
                .containsExactly(second, first, reinquiry, notice);
        for (String wrong : List.of(first.toString(), "a_b_c", "_2026-01-01T00:00:00Z_x")) {
            assertThatThrownBy(() -> approvals.list(null, wrong, null))
                    .isInstanceOfSatisfying(
                            ApiException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_QUERY));
        }

        login("P99999", Role.BUYER);
        assertThat(waiting()).isEmpty();
        login("P20101", Role.OPERATOR);
        assertThatThrownBy(this::waiting)
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN));
    }

    @Test
    void registeredRequestsWithoutAScopeAreFilled() {
        submissions.fillErpScope();
        assertThat(details.buyerDetail(PR, null).erpScope()).isEqualTo("IC");

        // 이미 겹친 번호는 어느 쪽이 맞는지 모르므로 채우지 않는다.
        jdbc.sql("UPDATE venfit.purchase_request SET erp_scope = NULL").update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status, request_key, erp_pr_no)
                        SELECT tenant_id, conversation_id, requester_emp_no, status, 'other', erp_pr_no FROM venfit.purchase_request
                        """)
                .update();
        submissions.fillErpScope();
        assertThat(details.buyerDetail(PR, null).erpScope()).isNull();
    }

    @Test
    void requesterDoesNotGetTheBuyerDetail() {
        login("M20101", Role.REQUESTER);
        assertThatThrownBy(() -> details.buyerDetail(PR, null))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    void buyerDoesNotGetTheRequesterDetail() {
        assertThatThrownBy(() -> details.requesterDetail(PR, null))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    /** U-020 */
    @Test
    void listShowsOnlyWhatTheRolesAllow() {
        UUID mine = request("P20101", null, "PR-MINE", "2026-12-01T00:00:00Z");
        request("M20102", "P99999", "PR-OTHER", "2026-12-02T00:00:00Z");
        UUID both = request("P20101", "P20101", "PR-BOTH", "2026-12-03T00:00:00Z");
        UUID foreign = request("P20101", "P20101", "PR-TENANT", "2026-12-04T00:00:00Z");
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET tenant_id = gen_random_uuid() WHERE purchase_request_id = ?")
                .param(foreign)
                .update();

        assertThat(ids(ALL)).containsExactlyInAnyOrder(PR, both);
        login("P20101", Role.REQUESTER);
        assertThat(ids(ALL)).containsExactly(both, mine);
        login("P20101", Role.REQUESTER, Role.BUYER);
        assertThat(ids(ALL)).containsExactlyInAnyOrder(PR, both, mine);
        assertThat(ids(new Filter(true, null, null, null, null, null))).containsExactly(both, mine);
        assertThat(ids(prNo("PR-MINE"))).containsExactly(mine);
        assertThat(ids(prNo("PR-MIN"))).isEmpty();
        assertThat(ids(prNo("PR-OTHER"))).isEmpty();
        assertThat(ids(prNo("PR-TENANT"))).isEmpty();

        login("P20101", Role.BUYER);
        assertThat(ids(new Filter(true, null, null, null, null, null))).isEmpty();
        login("P20101", Role.ADMIN, Role.OPERATOR);
        assertThatThrownBy(() -> ids(ALL))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN));
    }

    @Test
    void listKeepsDeletedRequestsButNotUnregisteredOnes() {
        for (String status :
                List.of(
                        "DRAFTING",
                        "ANSWER_WAIT",
                        "CONFIRM_WAIT",
                        "SUBMITTING",
                        "RESULT_WAIT",
                        "CORRECTION_WAIT",
                        "CANCELLED")) {
            jdbc.sql("UPDATE venfit.purchase_request SET status = ?").param(status).update();
            assertThat(ids(ALL)).as(status).isEmpty();
        }
        record("MAIL_SENT");
        jdbc.sql("UPDATE venfit.purchase_request SET status = 'DELETED', deleted_at = now()")
                .update();
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'PR_DELETED'")
                .update();
        Summary deleted = only(ALL);
        assertThat(deleted.status()).isEqualTo("DELETED");
        assertThat(deleted.deletedAt()).isNotNull();
        assertThat(deleted.itemNames()).isEmpty();
        assertThat(deleted.lineCount()).isZero();
        assertThat(deleted.stage()).isEqualTo(Stage.RFQ);
    }

    @Test
    void listFollowsTheDetailForStageAndHold() {
        assertThat(only(ALL).stage()).isNull();
        UUID second = line(PR, 2, "둘째 100% 품목");
        record("MAIL_SENT");
        record("RECOMMEND_DONE", second);
        assertThat(only(ALL).stage())
                .isEqualTo(Stage.RECOMMEND)
                .isEqualTo(details.lines(PR).stage());
        assertThat(ids(stage(Stage.RECOMMEND))).containsExactly(PR);
        assertThat(ids(stage(Stage.RFQ))).isEmpty();
        assertThat(only(ALL).onHold()).isFalse();
        record("HOLD", second);
        assertThat(only(ALL).onHold()).isTrue();
        record("RESUME", second);
        record("HOLD", null);
        assertThat(only(ALL).onHold()).isTrue();
        assertThat(only(ALL).lineCount()).isEqualTo(2);
        assertThat(only(ALL).itemNames()).hasSize(2).last().isEqualTo("둘째 100% 품목");
        assertThat(ids(q("100% 품"))).containsExactly(PR);
        assertThat(ids(q("1_0%"))).isEmpty();

        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED' WHERE purchase_request_line_id = ?")
                .param(second)
                .update();
        assertThat(only(ALL).lineCount()).isEqualTo(1);
        assertThat(only(ALL).itemNames()).hasSize(1);
        assertThat(only(ALL).stage()).isEqualTo(Stage.RFQ);
        assertThat(ids(q("둘째"))).isEmpty();
    }

    @Test
    void listPagesWithoutGapsWhenTimesAreEqual() {
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = NULL").update();
        for (int i = 0; i < 25; i++) {
            request(
                    "M20101",
                    "P20101",
                    "PR-" + i,
                    "2026-12-0" + (1 + i / 10) + "T00:00:00.123456Z");
        }
        var all = page(null, 100);
        assertThat(all.data()).hasSize(25);
        assertThat(all.meta().nextCursor()).isNull();
        assertThat(page(null, null).data()).hasSize(20);

        List<UUID> seen = new ArrayList<>();
        String cursor = null;
        do {
            var page = page(cursor, 7);
            page.data().forEach(s -> seen.add(s.purchaseRequestId()));
            cursor = page.meta().nextCursor();
        } while (cursor != null);
        assertThat(seen)
                .containsExactlyElementsOf(
                        all.data().stream().map(Summary::purchaseRequestId).toList());
        assertThat(all.data().getFirst().erpPrNo()).startsWith("PR-2");
    }

    @Test
    void listPeriodIsInKoreanDaysIncludingBothEnds() {
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = NULL").update();
        request("M20101", "P20101", "BEFORE", "2026-12-09T14:59:59.999999Z");
        UUID first = request("M20101", "P20101", "FIRST", "2026-12-09T15:00:00Z");
        UUID last = request("M20101", "P20101", "LAST", "2026-12-11T14:59:59.999999Z");
        request("M20101", "P20101", "AFTER", "2026-12-11T15:00:00Z");
        assertThat(
                        ids(
                                new Filter(
                                        false,
                                        null,
                                        null,
                                        null,
                                        LocalDate.of(2026, 12, 10),
                                        LocalDate.of(2026, 12, 11))))
                .containsExactly(last, first);
    }

    @Test
    void listRefusesTimesTheDatabaseCannotRead() {
        // 한국 0001-01-01의 시작은 UTC로 0년이다.
        for (LocalDate date :
                List.of(
                        LocalDate.MIN,
                        LocalDate.of(1, 1, 1),
                        LocalDate.of(10000, 1, 1),
                        LocalDate.of(10000, 1, 2),
                        LocalDate.MAX)) {
            refusedQuery("to", period(null, date), null);
            if (!date.equals(LocalDate.of(10000, 1, 1))) { // 한국 자정이 아직 UTC 9999년이다
                refusedQuery("from", period(date, null), null);
            }
        }
        for (String time :
                List.of(
                        Instant.MIN.toString(),
                        "0000-12-31T23:59:59Z",
                        "+10000-01-01T00:00:00Z",
                        Instant.MAX.toString())) {
            refusedQuery("cursor", ALL, time + "_" + PR);
        }

        assertThat(ids(period(LocalDate.of(1, 1, 2), LocalDate.of(9999, 12, 31))))
                .containsExactly(PR);
        assertThat(ids(period(LocalDate.of(10000, 1, 1), null))).isEmpty();
        assertThat(page("9999-12-31T23:59:59.999999999Z_" + PR, null).data()).hasSize(1);
        assertThat(page("0001-01-01T00:00:00Z_" + PR, null).data()).isEmpty();
    }

    private void refusedQuery(String field, Filter filter, String cursor) {
        assertThatThrownBy(() -> details.list(filter, cursor, null))
                .as(field + " " + filter + " " + cursor)
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> {
                            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_QUERY);
                            assertThat(e.details()).isEqualTo(List.of(field));
                        });
    }

    private static Filter period(LocalDate from, LocalDate to) {
        return new Filter(false, null, null, null, from, to);
    }

    private static final Filter ALL = new Filter(false, null, null, null, null, null);

    private static Filter q(String q) {
        return new Filter(false, q, null, null, null, null);
    }

    private static Filter prNo(String prNo) {
        return new Filter(false, null, prNo, null, null, null);
    }

    private static Filter stage(Stage stage) {
        return new Filter(false, null, null, stage, null, null);
    }

    private Page<Summary> page(String cursor, Integer limit) {
        return details.list(ALL, cursor, limit);
    }

    private List<UUID> ids(Filter filter) {
        return details.list(filter, null, null).data().stream()
                .map(Summary::purchaseRequestId)
                .toList();
    }

    private Summary only(Filter filter) {
        var found = details.list(filter, null, null).data();
        assertThat(found).hasSize(1);
        return found.getFirst();
    }

    private UUID request(String requester, String buyer, String prNo, String createdAt) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key, erp_pr_no, created_at)
                        SELECT tenant_id, conversation_id, ?, ?, 'REGISTERED', ?, ?, ?::timestamptz FROM venfit.purchase_request WHERE purchase_request_id = ?
                        RETURNING purchase_request_id\
                        """)
                .params(requester, buyer, prNo, prNo, createdAt, PR)
                .query(UUID.class)
                .single();
    }

    private UUID line(UUID purchaseRequestId, int lineNo, String itemName) {
        return jdbc.sql(
                        "INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, item_name, line_status) VALUES (?, ?, ?, ?, ?, 'REGISTERED') RETURNING purchase_request_line_id")
                .params(TENANT, purchaseRequestId, lineNo, itemName, itemName)
                .query(UUID.class)
                .single();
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
        return lines().getFirst().stage();
    }

    private List<Line> lines() {
        return details.lines(PR).lines().stream()
                .map(PurchaseRequestDetails.BuyerLine::line)
                .toList();
    }

    private boolean onHold() {
        return lines().getFirst().onHold();
    }

    private void record(String kind) {
        record(kind, LINE);
    }

    private void record(String kind, UUID lineId) {
        jdbc.sql(
                        "INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind) VALUES (?, ?, ?, ?, 'SYSTEM')")
                .params(TENANT, PR, lineId, kind)
                .update();
    }

    private UUID rfq() {
        return jdbc.sql(
                        "INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status) VALUES (?, ?, 'STANDARD', '{}', now(), 'P20101', 'OPEN') RETURNING rfq_id")
                .params(TENANT, LINE)
                .query(UUID.class)
                .single();
    }

    /** U-034는 언제나 같은 승인 항목을 준다. */
    private List<NextAction> actions() {
        var actions = details.buyerDetail(PR, null).nextActions();
        assertThat(waiting().stream().map(this::action).toList())
                .containsExactlyInAnyOrderElementsOf(
                        actions.stream().filter(a -> a.type().startsWith("APPROVE_")).toList());
        return actions;
    }

    private List<Approval> waiting() {
        return approvals.list(null, null, null).data();
    }

    private NextAction action(Approval approval) {
        return switch (approval.type()) {
            case NEGO_TARGET -> action("APPROVE_NEGOTIATION_TARGET", version(approval.draftId()));
            case ERP_TRANSFER -> action("APPROVE_ERP_TRANSFER", approval.draftId());
            default -> action("APPROVE_MAIL", approval.draftId());
        };
    }

    private static NextAction action(String type, UUID target) {
        return new NextAction(type, target, LINE);
    }

    private UUID vendor(long vendorId) {
        return jdbc.sql("SELECT rfq_vendor_id FROM venfit.rfq_vendor WHERE vendor_id = ?")
                .param(vendorId)
                .query(UUID.class)
                .single();
    }

    private UUID rfqVendor(UUID rfqId, long vendorId, String status) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.rfq_vendor (tenant_id, rfq_id, vendor_id, selected_by, selected_at, reply_deadline, status)
                        VALUES (?, ?, ?, 'P20101', now(), now() + interval '1 day', ?) RETURNING rfq_vendor_id\
                        """)
                .params(TENANT, rfqId, vendorId, status)
                .query(UUID.class)
                .single();
    }

    private void sent(UUID rfqVendorId) {
        jdbc.sql("UPDATE venfit.rfq_vendor SET sent_at = now() WHERE rfq_vendor_id = ?")
                .param(rfqVendorId)
                .update();
    }

    private UUID draft(String kind, UUID rfqVendorId, String status) {
        UUID draft =
                jdbc.sql(
                                "INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no) VALUES (?, ?, ?, ?, 1) RETURNING draft_id")
                        .params(TENANT, kind, rfqVendorId, status)
                        .query(UUID.class)
                        .single();
        addVersion(draft);
        return draft;
    }

    /** 초안의 최신 판. */
    private UUID version(UUID draftId) {
        return jdbc.sql(
                        "SELECT draft_version_id FROM venfit.draft_version WHERE draft_id = ? ORDER BY version_no DESC LIMIT 1")
                .param(draftId)
                .query(UUID.class)
                .single();
    }

    private UUID quote(UUID rfqVendorId, int version) {
        return jdbc.sql(
                        """
                        WITH m AS (INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id, received_at, process_status, reply_type)
                                   VALUES (:tenant, 'IN', 'IC', gen_random_uuid()::text, :vendor, now(), 'LINKED', 'QUOTE') RETURNING mail_message_id),
                             q AS (INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status,
                                                             vendor_quote_no, raw_item_text, item_match, quoted_qty, uom, final_amount, unit_price,
                                                             lead_time_days, lead_time_basis, valid_until, source_locations, field_status, status, is_latest)
                                   SELECT :tenant, :vendor, :version, :relation, mail_message_id, 'CONVERTED',
                                          :number, '핀', '{"matched":true}', 2, 'EA', 20, 10,
                                          4, 'CALENDAR_DAYS', current_date + 30, '{}', '{}', 'VALID', true FROM m RETURNING quote_id)
                        UPDATE venfit.rfq_vendor SET latest_quote_id = q.quote_id FROM q
                        WHERE rfq_vendor_id = :vendor RETURNING q.quote_id\
                        """)
                .param("tenant", TENANT)
                .param("vendor", rfqVendorId)
                .param("version", version)
                .param("relation", version == 1 ? "ORIGINAL" : "REVISED")
                .param("number", "Q-" + version)
                .query(UUID.class)
                .single();
    }

    private UUID review(UUID rfqVendorId, UUID quoteId, int version) {
        return jdbc.sql(
                        """
                        WITH c AS (INSERT INTO venfit.quote_comparison (tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom,
                                                                        assumed_order_date, calendar_key, status, created_at)
                                   SELECT :tenant, :line, :version, 'FINAL_REVIEW', 2, 'EA', '2026-12-25', 'KR_DEFAULT:v1', 'READY',
                                          updated_at + interval '1 second' FROM venfit.quote WHERE quote_id = :quote RETURNING quote_comparison_id)
                        INSERT INTO venfit.quote_comparison_row (tenant_id, quote_comparison_id, rfq_vendor_id, quote_id, inclusion, meets_required)
                        SELECT :tenant, quote_comparison_id, :vendor, :quote, 'INCLUDED', true FROM c RETURNING quote_comparison_id\
                        """)
                .param("tenant", TENANT)
                .param("line", LINE)
                .param("vendor", rfqVendorId)
                .param("quote", quoteId)
                .param("version", version)
                .query(UUID.class)
                .single();
    }

    private void linkReview(UUID bundle, UUID review) {
        jdbc.sql("UPDATE venfit.draft SET quote_comparison_id = ? WHERE draft_id = ?")
                .params(review, bundle)
                .update();
    }

    private UUID transfer(String status) {
        UUID draft =
                jdbc.sql(
                                "INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, status, current_version_no) VALUES (?, 'ERP_TRANSFER', ?, ?, 1) RETURNING draft_id")
                        .params(TENANT, LINE, status)
                        .query(UUID.class)
                        .single();
        addVersion(draft);
        return draft;
    }

    private void addVersion(UUID draftId) {
        jdbc.sql(
                        "INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash) VALUES (?, ?, 1, '{}', 'h')")
                .params(TENANT, draftId)
                .update();
    }

    private void status(UUID draftId, String status) {
        jdbc.sql("UPDATE venfit.draft SET status = ? WHERE draft_id = ?")
                .params(status, draftId)
                .update();
    }

    /** 묶음의 접수를 모두 확인하고 내용도 일치한 상태로 만든다. */
    private void received(UUID draftId) {
        jdbc.sql(
                        """
                        UPDATE venfit.handoff_receipt SET status = 'RECEIVED', matched = true
                        WHERE draft_version_id IN (SELECT draft_version_id FROM venfit.draft_version WHERE draft_id = ?)\
                        """)
                .param(draftId)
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
