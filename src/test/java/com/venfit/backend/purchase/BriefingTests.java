package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.purchase.Briefings.Group;
import com.venfit.backend.purchase.Briefings.Item;
import com.venfit.backend.purchase.Briefings.Type;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.quote.Quotes;
import com.venfit.backend.quote.TestQuoteSupport;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.temp.TempCommon;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** U-030 */
@IntegrationTest
@Import(TestQuoteSupport.class)
class BriefingTests {

    private static final UUID TENANT = PurchaseRequestDetailsTests.TENANT;
    private static final UUID PR = PurchaseRequestDetailsTests.PR;
    private static final UUID LINE = PurchaseRequestDetailsTests.LINE;

    @Autowired Briefings briefings;
    @Autowired StatusToolController statusTool;
    @Autowired Quotes quotes;
    @Autowired QuoteComparisons comparisons;
    @Autowired RfqLines lines;
    @Autowired Access access;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;

    @BeforeEach
    void reset() {
        TestQuoteSupport.reset();
    }

    @AfterEach
    void restoreUser() {
        login("P20101", Role.BUYER);
    }

    @Test
    void aRequestMovesFromNewToTheTargetChoice() {
        jdbc.sql("UPDATE venfit.eval_run SET status = 'RANKING', result = NULL").update();
        assertThat(all()).containsExactly(line(Type.RECOMMENDATION_IN_PROGRESS, null, false));
        jdbc.sql("UPDATE venfit.eval_run SET status = 'DONE', result = 'RECOMMENDED'").update();
        assertThat(all())
                .containsExactly(line(Type.RECOMMENDATION_DONE, "SELECT_RFQ_TARGET", false));
        jdbc.sql("UPDATE venfit.eval_run SET result = 'NONE'").update();
        assertThat(all()).containsExactly(line(Type.RECOMMENDATION_DONE, null, false));

        // 보류한 업무도 빼지 않지만 할 일은 주지 않는다.
        jdbc.sql("UPDATE venfit.eval_run SET result = 'RECOMMENDED'").update();
        hold();
        assertThat(all()).containsExactly(line(Type.RECOMMENDATION_DONE, null, true));

        jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        jdbc.sql("DELETE FROM venfit.eval_run").update();
        // 품목행이 여럿이어도 신규 구매요청은 한 건이다.
        jdbc.sql(
                        "INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status) VALUES (?, ?, 2, '둘째 행', 'REGISTERED')")
                .params(TENANT, PR)
                .update();
        assertThat(all())
                .containsExactly(new Item(Type.NEW_PR, PR, null, null, null, null, null, true));
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'PR_DELETED'")
                .update();
        assertThat(all()).isEmpty();
    }

    @Test
    void onlyTheLatestRecommendationFailureOrStopIsShown() {
        UUID latest =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria, created_at)
                                VALUES (?, ?, 'ADDED_CONDITION', 'briefing-recommendation', 'FAILED', '{}', clock_timestamp()) RETURNING eval_run_id
                                """)
                        .params(TENANT, LINE)
                        .query(UUID.class)
                        .single();
        assertThat(all()).containsExactly(line(Type.RECOMMENDATION_FAILED, null, false));

        jdbc.sql("UPDATE venfit.eval_run SET status = 'STOPPED' WHERE eval_run_id = ?")
                .param(latest)
                .update();
        hold();
        assertThat(all()).containsExactly(line(Type.RECOMMENDATION_STOPPED, null, true));
    }

    @Test
    void aFinalReviewLeavesSelectionPendingUntilTheLineClosesOrTheBuyerSelects() {
        UUID vendor = vendor(rfq(), 1014, "REPLY_WAIT", "3 days");
        UUID quote = quote(vendor, "196,000");
        compare();
        assertThat(all()).noneMatch(i -> i.type() == Type.VENDOR_SELECTION_PENDING);

        markFinalReview();
        assertThat(group(Group.NO_DUE)).contains(line(Type.VENDOR_SELECTION_PENDING, null, false));

        transferDraftForFinalReview();
        assertThat(group(Group.NO_DUE))
                .contains(line(Type.VENDOR_SELECTION_PENDING, "SELECT_VENDOR", false));

        hold();
        assertThat(group(Group.NO_DUE)).contains(line(Type.VENDOR_SELECTION_PENDING, null, true));

        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'PR_DELETED'")
                .update();
        assertThat(all()).noneMatch(i -> i.type() == Type.VENDOR_SELECTION_PENDING);
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = NULL, closed_reason = NULL")
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = ?,
                            selection_reason = '납기', selected_by = 'P20101', selected_at = now()
                        """)
                .params(vendor, quote)
                .update();
        assertThat(all()).noneMatch(i -> i.type() == Type.VENDOR_SELECTION_PENDING);
    }

    @Test
    void aNewEffectiveQuoteHidesOnlyTheSelectionAction() {
        UUID vendor = vendor(rfq(), 1014, "REPLY_WAIT", "3 days");
        quote(vendor, "196,000");
        compare();
        markFinalReview();
        transferDraftForFinalReview();

        UUID revised = quote(vendor, "190,000");
        assertThat(comparisons.activeQuoteByVendor(LINE)).containsEntry(vendor, revised);
        assertThat(group(Group.NO_DUE)).contains(line(Type.VENDOR_SELECTION_PENDING, null, false));
    }

    @Test
    void anEditedQuoteHidesOnlyTheSelectionAction() {
        UUID quote = quote(vendor(rfq(), 1014, "REPLY_WAIT", "3 days"), "196,000");
        compare();
        markFinalReview();
        transferDraftForFinalReview();

        jdbc.sql(
                        "UPDATE venfit.quote SET updated_at = clock_timestamp(), final_amount = 190000 WHERE quote_id = ?")
                .param(quote)
                .update();
        assertThat(group(Group.NO_DUE)).contains(line(Type.VENDOR_SELECTION_PENDING, null, false));
    }

    @Test
    void theBriefingToolChecksFreshnessWithoutALoggedInBuyer() {
        UUID vendor = vendor(rfq(), 1014, "REPLY_WAIT", "3 days");
        quote(vendor, "196,000");
        compare();
        markFinalReview();
        transferDraftForFinalReview();
        ToolRun run = new ToolRun(UUID.randomUUID(), "CHAT", "P20101");
        TempCommon.user = null;

        var fresh = statusTool.briefing(run);
        assertThat(fresh.meta()).isNull();
        assertThat(fresh.data().groups().get(Group.NO_DUE))
                .contains(line(Type.VENDOR_SELECTION_PENDING, "SELECT_VENDOR", false));

        login("P20101", Role.BUYER);
        quote(vendor, "190,000");
        TempCommon.user = null;
        var stale = statusTool.briefing(run);
        assertThat(stale.meta()).isNull();
        assertThat(stale.data().groups().get(Group.NO_DUE))
                .contains(line(Type.VENDOR_SELECTION_PENDING, null, false));
    }

    @Test
    void vendorWorkIsGroupedByTheReplyDeadline() {
        UUID rfq = rfq();
        vendor(rfq, 1014, "REPLY_WAIT", "3 days");
        vendor(rfq, 1016, "REPLY_WAIT", "2 days");
        UUID overdue = vendor(rfq, 1001, "NO_REPLY", "-1 hours");
        assertThat(types(Group.OVERDUE)).containsExactly("DEADLINE 한결세라믹");
        assertThat(types(Group.UPCOMING)).containsExactly("DEADLINE 진공그립텍", "DEADLINE 유니진공");
        assertThat(types(Group.NO_DUE)).isEmpty();

        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET needs_buyer_reply = true, status = 'REPLIED_NO_QUOTE' WHERE vendor_id = 1014")
                .update();
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'REMOVED' WHERE vendor_id = 1016").update();
        draft("RFQ_MAIL", 1001);
        assertThat(types(Group.UPCOMING)).containsExactly("VENDOR_QUESTION 유니진공");
        assertThat(types(Group.OVERDUE))
                .containsExactly("APPROVAL_PENDING 한결세라믹", "DEADLINE 한결세라믹");
        assertThat(group(Group.OVERDUE).getFirst().nextAction()).isEqualTo("APPROVE_MAIL");
        hold();
        assertThat(all()).hasSize(3).allMatch(i -> i.onHold() && i.nextAction() == null);

        // 지금 기한 뒤에 받은 견적으로 진행하기로 정한 업체는 기한 초과에서 빠지고, 기한을 새로 연장하면 다시 나온다.
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, target_type, target_id, actor_kind, actor, detail)
                        VALUES (?, ?, ?, 'STATUS_CHANGED', 'PURCHASE_REQUEST_LINE', ?, 'USER', 'P20101',
                                jsonb_build_object('deadline_action', 'REVIEW_RECEIVED',
                                                   'response', jsonb_build_object('vendors', jsonb_build_array(jsonb_build_object('rfqVendorId', ?::text)))))
                        """)
                .params(TENANT, PR, LINE, LINE, overdue)
                .update();
        assertThat(types(Group.OVERDUE)).containsExactly("APPROVAL_PENDING 한결세라믹");
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = now() + interval '1 day', status = 'REPLY_WAIT' WHERE rfq_vendor_id = ?")
                .param(overdue)
                .update();
        assertThat(types(Group.UPCOMING))
                .containsExactly(
                        "APPROVAL_PENDING 한결세라믹", "DEADLINE 한결세라믹", "VENDOR_QUESTION 유니진공");
    }

    @Test
    void todayIsTheKoreanDay() {
        Instant now = Instant.parse("2026-12-29T14:30:00Z"); // 한국 시간 23:30
        assertThat(Briefings.group(now.minusMillis(1), now)).isEqualTo(Group.OVERDUE);
        assertThat(Briefings.group(now, now)).isEqualTo(Group.DUE_TODAY);
        assertThat(Briefings.group(Instant.parse("2026-12-29T14:59:59Z"), now))
                .isEqualTo(Group.DUE_TODAY);
        assertThat(Briefings.group(Instant.parse("2026-12-29T15:00:00Z"), now))
                .isEqualTo(Group.UPCOMING);
        assertThat(Briefings.group(null, now)).isEqualTo(Group.NO_DUE);
    }

    /** 회신은 그 회신을 담은 비교표가 생기면 사라지고, 새 회신이 오면 다시 나온다. */
    @Test
    void aReplyStaysUntilAComparisonHoldsIt() {
        UUID vendor = vendor(rfq(), 1014, "REPLY_WAIT", "3 days");
        quote(vendor, "196,000");
        assertThat(arrived()).isEqualTo(1);
        compare();
        assertThat(arrived()).isZero();

        // 분류하기 전에는 아직 볼 것이 남은 회신이고, 견적이 아니면 비교표를 바꾸지 않는다.
        UUID thanks = reply(vendor, null, "감사합니다");
        assertThat(arrived()).isEqualTo(1);
        classified(thanks, "ACK");
        assertThat(arrived()).isZero();

        // 비교하지 않은 견적은 뒤에 견적 아닌 회신이 와도 남는다.
        UUID revised = quote(vendor, "190,000");
        assertThat(arrived()).isEqualTo(1);
        classified(reply(vendor, null, "잘 부탁드립니다"), "ACK");
        assertThat(arrived()).isEqualTo(1);
        compare();
        assertThat(arrived()).isZero();
        // 담당자가 값을 고치면 비교표를 다시 만들어야 한다.
        jdbc.sql("UPDATE venfit.quote SET updated_at = clock_timestamp() WHERE quote_id = ?")
                .param(revised)
                .update();
        assertThat(arrived()).isEqualTo(1);
        compare();
        assertThat(arrived()).isZero();

        // 분류 전에 비교해 보류로 남은 업체는 견적 아닌 회신으로 밝혀지면 다시 비교해야 한다.
        UUID unread = reply(vendor, null, "확인 중입니다");
        jdbc.sql(
                        "UPDATE venfit.quote_comparison_row SET inclusion = 'HOLD', quote_id = NULL WHERE rfq_vendor_id = ?")
                .param(vendor)
                .update();
        assertThat(arrived()).isZero();
        classified(unread, "ACK");
        assertThat(arrived()).isEqualTo(1);
    }

    /** 견적 없는 회신으로 비교표에 들어간 업체가 새로 보낸 회신은 아직 비교표에 없다. */
    @Test
    void aNewReplyAfterOneWithoutAQuoteIsShown() {
        UUID rfq = rfq();
        UUID vendor = vendor(rfq, 1014, "REPLY_WAIT", "3 days");
        quote(vendor(rfq, 1001, "REPLY_WAIT", "3 days"), "196,000");
        classified(reply(vendor, null, "확인 중입니다"), "ACK");
        compare();
        assertThat(arrived()).isZero();
        UUID next = reply(vendor, null, "견적 보냅니다");
        assertThat(arrived()).isEqualTo(1);
        classified(next, "ACK");
        assertThat(arrived()).isZero();

        // 기한이 지난 뒤에 왔으면 비교표가 있어도 분류할 때까지 보여 준다.
        jdbc.sql(
                        "UPDATE venfit.quote_comparison_row SET inclusion_reason = NULL WHERE rfq_vendor_id = ?")
                .param(vendor)
                .update();
        UUID late = reply(vendor, null, "늦었습니다");
        assertThat(arrived()).isZero();
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = (SELECT received_at - interval '1 millisecond' FROM venfit.mail_message WHERE mail_message_id = ?) WHERE rfq_vendor_id = ?")
                .params(late, vendor)
                .update();
        assertThat(arrived()).isEqualTo(1);
        classified(late, "ACK");
        assertThat(arrived()).isZero();
    }

    @Test
    void aQuestionNeedingAnAnswerIsOnlyAnArrivedReplyWhenItHasAQuote() {
        UUID vendor = vendor(rfq(), 1014, "REPLIED_NO_QUOTE", "3 days");
        reply(vendor, "QUESTION", "납기를 변경할 수 있나요?");
        jdbc.sql("UPDATE venfit.rfq_vendor SET needs_buyer_reply = true WHERE rfq_vendor_id = ?")
                .param(vendor)
                .update();
        assertThat(types(Group.UPCOMING)).containsExactly("VENDOR_QUESTION 유니진공");
        assertThat(arrived()).isZero();

        UUID quote = quote(vendor, "196,000");
        jdbc.sql(
                        "UPDATE venfit.mail_message SET reply_type = 'QUESTION' WHERE mail_message_id = (SELECT mail_message_id FROM venfit.quote WHERE quote_id = ?)")
                .param(quote)
                .update();
        assertThat(types(Group.UPCOMING)).containsExactly("VENDOR_QUESTION 유니진공");
        assertThat(arrived()).isEqualTo(1);
        compare();
        assertThat(arrived()).isZero();
    }

    /** 기한 뒤에 온 견적은 담당자가 반영 여부를 정할 때까지 남고, 견적 아닌 회신은 비교표에 들어가지 않아 나오지 않는다. */
    @Test
    void lateRepliesWaitOnlyForADecision() {
        UUID vendor = vendor(rfq(), 1014, "NO_REPLY", "-1 hours");
        // 분류하기 전에는 견적일 수 있어 보여 준다.
        UUID unread = reply(vendor, null, "늦어서 죄송합니다");
        assertThat(arrived()).isEqualTo(1);
        classified(unread, "ACK");
        assertThat(arrived()).isZero();
        UUID late = quote(vendor, "196,000");
        assertThat(arrived()).isEqualTo(1);
        jdbc.sql("UPDATE venfit.quote SET late_decision = 'DECLINED' WHERE quote_id = ?")
                .param(late)
                .update();
        assertThat(arrived()).isZero();
    }

    @Test
    void transferResultsWaitForTheBuyer() {
        UUID transfer =
                jdbc.sql(
                                "INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, status, current_version_no) VALUES (?, 'ERP_TRANSFER', ?, 'EXECUTING', 1) RETURNING draft_id")
                        .params(TENANT, LINE)
                        .query(UUID.class)
                        .single();
        for (String status : List.of("EXECUTING", "PARTIAL", "DONE")) {
            transfer(transfer, status);
            assertThat(all()).as(status).noneMatch(i -> i.type() == Type.HANDOFF_RESULT);
        }
        for (String status : List.of("CORRECTION_WAIT", "REPLY_REVIEW_WAIT")) {
            transfer(transfer, status);
            assertThat(all()).as(status).contains(line(Type.HANDOFF_RESULT, null, false));
        }
    }

    @Test
    void onlyTheBuyersOwnWorkIsShown() throws Exception {
        mvc.perform(get("/api/v1/briefing"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.groups.OVERDUE").isEmpty())
                .andExpect(jsonPath("$.data.groups.DUE_TODAY").isEmpty())
                .andExpect(jsonPath("$.data.groups.UPCOMING").isEmpty())
                .andExpect(jsonPath("$.data.groups.NO_DUE[0].type").value("RECOMMENDATION_DONE"))
                .andExpect(jsonPath("$.data.groups.NO_DUE[0].vendorId").doesNotExist())
                .andExpect(jsonPath("$.data.asOf").exists())
                .andExpect(jsonPath("$.meta").doesNotExist());
        login("P20102", Role.BUYER);
        assertThat(all()).isEmpty();
        login("P20101", Role.REQUESTER);
        assertThatThrownBy(() -> briefings.read())
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN));
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.purchase_request_line SET tenant_id = gen_random_uuid()").update();
        assertThat(all()).isEmpty();
    }

    /** 한 종류를 읽지 못해도 나머지를 주고, 비어 있는 것과 구별되게 알린다. */
    @Test
    void aFailedPartIsReportedAndTheRestIsShown() {
        JdbcClient flaky = mock(JdbcClient.class, delegatesTo(jdbc));
        doThrow(new QueryTimeoutException("시험"))
                .when(flaky)
                .sql(contains("AND v.needs_buyer_reply"));
        var read = new Briefings(lines, access, flaky, comparisons).read("P20101");
        assertThat(read.meta().partial()).isTrue();
        assertThat(read.meta().failedSources()).containsExactly("VENDOR_QUESTION");
        assertThat(read.data().groups().get(Group.NO_DUE))
                .containsExactly(line(Type.RECOMMENDATION_DONE, "SELECT_RFQ_TARGET", false));
    }

    @Test
    void aFailedFreshnessCheckIsReportedAsAPartialBriefing() {
        quote(vendor(rfq(), 1014, "REPLY_WAIT", "3 days"), "196,000");
        compare();
        markFinalReview();
        transferDraftForFinalReview();
        draft("RFQ_MAIL", 1014);
        QuoteComparisons flaky = mock(QuoteComparisons.class);
        doThrow(new QueryTimeoutException("시험"))
                .when(flaky)
                .areReviewQuotesFresh(any(), any(), any());

        var read = new Briefings(lines, access, jdbc, flaky).read("P20101");
        assertThat(read.meta().partial()).isTrue();
        assertThat(read.meta().failedSources()).containsExactly("VENDOR_SELECTION_PENDING");
        assertThat(read.data().groups().values().stream().flatMap(List::stream).map(Item::type))
                .contains(Type.APPROVAL_PENDING)
                .doesNotContain(Type.VENDOR_SELECTION_PENDING);
    }

    private List<Item> group(Group group) {
        return briefings.read().data().groups().get(group);
    }

    private List<Item> all() {
        var read = briefings.read();
        assertThat(read.meta()).isNull();
        return read.data().groups().values().stream().flatMap(List::stream).toList();
    }

    /** 회신 기한과 무관한 추천 결과는 뺀다. */
    private List<String> types(Group group) {
        return group(group).stream()
                .filter(i -> i.type() != Type.RECOMMENDATION_DONE)
                .map(i -> i.type() + " " + i.vendorName())
                .toList();
    }

    private long arrived() {
        return all().stream().filter(i -> i.type() == Type.REPLY_ARRIVED).count();
    }

    private static Item line(Type type, String nextAction, boolean onHold) {
        return new Item(type, PR, LINE, null, null, null, nextAction, onHold);
    }

    private void compare() {
        comparisons.compareForBuyer(LINE, new QuoteComparisons.CompareRequest(null, null));
    }

    private void markFinalReview() {
        jdbc.sql("UPDATE venfit.quote_comparison SET kind = 'FINAL_REVIEW', status = 'READY'")
                .update();
        jdbc.sql(
                        "UPDATE venfit.quote_comparison_row SET inclusion = 'INCLUDED', meets_required = true")
                .update();
    }

    private void transferDraftForFinalReview() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, quote_comparison_id, status, current_version_no)
                        SELECT tenant_id, 'ERP_TRANSFER', purchase_request_line_id, quote_comparison_id, 'WRITING', 1
                        FROM venfit.quote_comparison
                        """)
                .update();
    }

    private UUID quote(UUID vendor, String amount) {
        UUID quote =
                quotes.open(
                        reply(
                                vendor,
                                "QUOTE",
                                """
                                견적번호: Q-1
                                품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                                수량: 2 EA
                                합계: %s원
                                납기: 발주 후 9일 이내 입고 (달력일 기준)
                                """
                                        .formatted(amount)));
        quotes.extract(quote, new Quotes.ExtractRequest(null, null, null), LINE);
        return quote;
    }

    private UUID reply(UUID vendor, String type, String body) {
        UUID mail =
                jdbc.sql(
                                """
                                INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id, sender, subject, received_at, process_status, reply_type)
                                VALUES (?, 'IN', 'IC', gen_random_uuid()::text, ?, 'sales@v14.example', 'RE', clock_timestamp(), 'LINKED', ?) RETURNING mail_message_id\
                                """)
                        .params(TENANT, vendor, type)
                        .query(UUID.class)
                        .single();
        TestQuoteSupport.MAIL_BODIES.put(mail, body);
        return mail;
    }

    private void classified(UUID mail, String type) {
        jdbc.sql("UPDATE venfit.mail_message SET reply_type = ? WHERE mail_message_id = ?")
                .params(type, mail)
                .update();
    }

    private UUID rfq() {
        return jdbc.sql(
                        "INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status) VALUES (?, ?, 'STANDARD', '{}', now(), 'P20101', 'OPEN') RETURNING rfq_id")
                .params(TENANT, LINE)
                .query(UUID.class)
                .single();
    }

    private UUID vendor(UUID rfq, long vendorId, String status, String due) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.rfq_vendor (tenant_id, rfq_id, vendor_id, selected_by, selected_at, reply_deadline, status, sent_at)
                        VALUES (?, ?, ?, 'P20101', now(), now() + ?::interval, ?, now()) RETURNING rfq_vendor_id\
                        """)
                .params(TENANT, rfq, vendorId, due, status)
                .query(UUID.class)
                .single();
    }

    private void draft(String kind, long vendorId) {
        jdbc.sql(
                        """
                        WITH d AS (INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no)
                                   SELECT tenant_id, ?, rfq_vendor_id, 'APPROVAL_WAIT', 1 FROM venfit.rfq_vendor WHERE vendor_id = ? RETURNING tenant_id, draft_id)
                        INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash) SELECT tenant_id, draft_id, 1, '{}', 'h' FROM d\
                        """)
                .params(kind, vendorId)
                .update();
    }

    private void transfer(UUID draft, String status) {
        jdbc.sql("UPDATE venfit.draft SET status = ? WHERE draft_id = ?")
                .params(status, draft)
                .update();
    }

    private void hold() {
        jdbc.sql(
                        "INSERT INTO venfit.work_record (tenant_id, purchase_request_id, kind, actor_kind) VALUES (?, ?, 'HOLD', 'USER')")
                .params(TENANT, PR)
                .update();
    }

    private static void login(String empNo, Role... roles) {
        TempCommon.user = new CurrentUser(empNo, Set.of(roles));
    }
}
