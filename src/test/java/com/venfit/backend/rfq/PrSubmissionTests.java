package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.venfit.backend.ExposureTests;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(OutputCaptureExtension.class)
class PrSubmissionTests extends RfqApiTest {

    private static final String PR =
            "/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001";
    private static final String RECOMMENDATION =
            "/api/v1/purchase-request-lines/" + LINE + "/recommendation";

    @Autowired PlatformTransactionManager transactions;

    @BeforeEach
    void confirmedDemoDraft() {
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request SET status = 'CONFIRM_WAIT', request_key = NULL,
                            erp_pr_no = NULL, erp_scope = NULL, registered_at = NULL, buyer_emp_no = NULL
                        """)
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request_line SET line_status = 'READY', erp_line_ref = NULL, recommended_at = NULL
                        """)
                .update();
        jdbc.sql(
                        "UPDATE venfit.eval_run SET status = 'CANDIDATE_LOOKUP', result = NULL, completed_at = NULL")
                .update();
        jdbc.sql("UPDATE venfit.eval_candidate SET shown_round = NULL").update();
        login("M20101", Role.REQUESTER);
    }

    @Test
    void registersVdfDraftAndReadsMockAgentRecommendationForReturnedLine() {
        String key = key();
        var submitted = submit(key, 1);
        assertThat(submitted.status()).isEqualTo(202);
        assertThat(submitted.data().path("status").asString()).isEqualTo("STARTED");
        assertThat(submitted.data().path("executionId").asString()).isNotBlank();
        assertThat(submit(key, 1).data()).isEqualTo(submitted.data());
        assertThat(submit(key, 2).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(1);
        assertThat(ADAPTER.calls.getFirst().token()).isEqualTo("token-M20101-write");

        var result = read(PR + "/submission");
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.data().path("status").asString()).isEqualTo("REGISTERED");
        assertThat(result.data().path("erpPrNo").asString()).isEqualTo("0010001046");
        assertThat(result.data().path("erpDocStatus").asString()).isEqualTo("Approved");
        var line = result.data().path("lines").get(0);
        assertThat(line.path("erpLineRef").asString()).isEqualTo("00001");
        String lineId = line.path("purchaseRequestLineId").asString();
        assertThat(lineId).isEqualTo(LINE);
        assertThat(count("work_record WHERE kind = 'PR_REGISTERED'")).isEqualTo(1);
        assertThat(
                        count(
                                "task_run WHERE task = 'PUBLISH' AND payload ->> 'type' = 'pr.registered'"))
                .isEqualTo(1);

        String recommendation = "/api/v1/purchase-request-lines/" + lineId + "/recommendation";
        String choices = "/api/v1/purchase-request-lines/" + lineId + "/rfq-target-choices";
        login("P99999", Role.BUYER);
        assertThat(read(PR).status()).isEqualTo(404);
        assertThat(read(recommendation).status()).isEqualTo(404);
        assertThat(
                        write(
                                        choices,
                                        null,
                                        Map.of(
                                                "vendorId",
                                                1014,
                                                "action",
                                                "SELECTED",
                                                "evalCandidateId",
                                                "10000000-0000-4000-8000-000000000031"))
                                .status())
                .isEqualTo(404);

        login("P20101", Role.BUYER);
        assertThat(read(PR).data().path("erpScope").asString()).isEqualTo("IC");
        assertThat(read(recommendation).data().path("runs").get(0).path("vendors").size()).isZero();
        completeMockRecommendation();
        var resultAfterAgent = read(recommendation);
        assertThat(resultAfterAgent.status()).isEqualTo(200);
        var run = resultAfterAgent.data().path("runs").get(0);
        assertThat(run.path("shownRounds").asInt()).isEqualTo(1);
        assertThat(run.path("vendors").get(0).path("vendorName").asString()).isEqualTo("유니진공");
        assertThat(run.path("vendors").get(0).path("evalCandidateId").asString())
                .isEqualTo("10000000-0000-4000-8000-000000000031");
        assertThat(run.path("vendors").get(0).path("matchedSpecCount").asInt()).isEqualTo(1);
        assertThat(run.path("vendors").get(0).path("judgments").get(0).path("verdict").asString())
                .isEqualTo("MET");
        assertThat(read(recommendation + "?evalRunId=" + run.path("evalRunId").asString()).data())
                .isEqualTo(resultAfterAgent.data());
        assertThat(read(recommendation + "?evalRunId=" + UUID.randomUUID()).status())
                .isEqualTo(404);

        var vendor = run.path("vendors").get(0);
        var chosen =
                write(
                        choices,
                        null,
                        Map.of(
                                "vendorId",
                                1014,
                                "action",
                                "SELECTED",
                                "evalCandidateId",
                                vendor.path("evalCandidateId").asString()));
        assertThat(chosen.status()).isEqualTo(200);
        assertThat(chosen.data().path("selectedVendorIds").toString()).isEqualTo("[1014]");

        jdbc.sql(
                        "UPDATE venfit.eval_run SET fallback_ack_at = '2026-12-27T10:02:03+09:00', fallback_ack_by = 'P20101'")
                .update();
        assertThat(read(recommendation).data().path("runs").get(0).path("fallbackAckAt").asString())
                .isEqualTo("2026-12-27T01:02:03.000000Z");
    }

    @Test
    void registrationEventUsesResponseTraceId() throws Exception {
        var response =
                mvc.perform(
                                post(PR + "/submit")
                                        .header("Idempotency-Key", key())
                                        .contentType("application/json")
                                        .content("{\"confirmedVersionNo\":1}"))
                        .andReturn()
                        .getResponse();

        assertThat(response.getStatus()).isEqualTo(202);
        String trace = response.getHeader("X-Trace-Id");
        assertThat(trace).matches("[0-9a-f]{32}");
        assertThat(
                        value(
                                "SELECT payload ->> 'traceId' FROM venfit.task_run WHERE task = 'PUBLISH' AND payload ->> 'type' = 'pr.registered'"))
                .isEqualTo(trace);
    }

    @ParameterizedTest
    @CsvSource({
        "APPROVED,",
        "APPROVED,' '",
        "DOWN,P20101",
        "FORBIDDEN,P20101",
        "OTHER_PR,P20101",
    })
    void registersWithoutBuyerWhenErpDoesNotTellIt(String pr, String buyer) {
        ADAPTER.pr = pr;
        ADAPTER.buyerEmpNo = buyer;
        assertThat(submit(key(), 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("GET", "/erp/v1/purchase-requests/0010001046")).isEqualTo(1);
        // U-018도 같은 답을 받으면 비워 둔다.
        read(PR + "/submission");
        assertThat(ADAPTER.count("GET", "/erp/v1/purchase-requests/0010001046")).isEqualTo(2);
        assertThat(count("purchase_request WHERE status = 'REGISTERED' AND buyer_emp_no IS NULL"))
                .isEqualTo(1);
        assertThat(count("conversation WHERE channel = 'BUYER'")).isZero();
        assertThat(count("task_run WHERE task = 'PUBLISH'")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"AUTH_REQUIRED,401,AUTH_REQUIRED", "FORBIDDEN,403,ERP_FORBIDDEN", "DOWN,200,"})
    void recoveryKeepsTheRegistrationAndReportsAuthErrors(String pr, int status, String code) {
        ADAPTER.losePrResponse = true;
        submit(key(), 1);
        ADAPTER.pr = pr;
        var reply = read(PR + "/submission");
        assertThat(count("purchase_request WHERE status = 'REGISTERED' AND buyer_emp_no IS NULL"))
                .isEqualTo(1);
        assertThat(count("task_run WHERE task = 'PUBLISH'")).isEqualTo(1);
        assertThat(reply.status()).isEqualTo(status);
        if (code != null) {
            assertThat(reply.code()).isEqualTo(code);
            return;
        }
        assertThat(reply.data().path("status").asString()).isEqualTo("REGISTERED");
        assertThat(reply.data().path("erpPrNo").asString()).isEqualTo("0010001046");
        assertThat(reply.data().path("lines").size()).isEqualTo(1);
        assertThat(reply.data().path("erpDocStatus").isNull()).isTrue();
    }

    @Test
    void submissionFillsOnlyAMissingBuyerAndOpensTheConversationOnce() {
        ADAPTER.pr = "DOWN";
        assertThat(submit(key(), 1).status()).isEqualTo(202);
        assertThat(count("purchase_request WHERE buyer_emp_no IS NULL")).isEqualTo(1);

        ADAPTER.pr = "APPROVED";
        for (String told : new String[] {"P20101", "P20102"}) {
            ADAPTER.buyerEmpNo = told;
            assertThat(read(PR + "/submission").status()).isEqualTo(200);
            assertThat(value("SELECT buyer_emp_no FROM venfit.purchase_request"))
                    .isEqualTo("P20101");
            assertThat(
                            count(
                                    "conversation WHERE channel = 'BUYER' AND emp_no = 'P20101' AND session_key = '0010001046-00001'"))
                    .isEqualTo(1);
            assertThat(count("conversation WHERE channel = 'BUYER'")).isEqualTo(1);
        }
        assertThat(count("task_run WHERE task = 'PUBLISH'")).isEqualTo(1);
    }

    @Test
    void keepsTheSavedBuyerWhenErpDoesNotTellIt() {
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P20102'").update();
        ADAPTER.pr = "DOWN";
        assertThat(submit(key(), 1).status()).isEqualTo(202);
        assertThat(
                        count(
                                "purchase_request WHERE status = 'REGISTERED' AND buyer_emp_no = 'P20102'"))
                .isEqualTo(1);
    }

    @Test
    void acceptsNewKeyAfterErpRefusedTheTokenBeforeProcessing() {
        ADAPTER.refusePrToken = true;
        String refusedKey = key();
        assertThat(submit(refusedKey, 1).status()).isEqualTo(202);
        var refused = read(PR + "/submission");
        assertThat(refused.data().path("status").asString()).isEqualTo("CORRECTION_WAIT");
        assertThat(refused.data().path("rejectReason").asString()).isNotBlank();
        assertThat(ADAPTER.count("GET", "/erp/v1/purchase-requests")).isZero();
        assertThat(value("SELECT wait_kind FROM venfit.purchase_request")).isEqualTo("RETRY");
        assertThat(count("execution WHERE status = 'NOT_PROCESSED'")).isEqualTo(1);

        ADAPTER.refusePrToken = false;
        long sent = ADAPTER.count("POST", "/erp/v1/purchase-requests");
        assertThat(submit(refusedKey, 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(sent);
        assertThat(submit(key(), 2).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(submit(key(), 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(sent + 1);
        var registered = read(PR + "/submission").data();
        assertThat(registered.path("status").asString()).isEqualTo("REGISTERED");
        assertThat(registered.path("rejectReason").isNull()).isTrue();
    }

    @Test
    void keepsWaitingWhenErpReturnsThePrNumberOfAnotherRequest() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status, request_key, erp_pr_no, erp_scope)
                        SELECT tenant_id, conversation_id, requester_emp_no, 'REGISTERED', 'other', '0010001046', 'IC' FROM venfit.purchase_request
                        """)
                .update();
        String key = key();
        assertThat(submit(key, 1).status()).isEqualTo(202);
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("RESULT_WAIT");
        assertThat(submit(key, 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(1);
        assertThat(count("purchase_request WHERE erp_pr_no = '0010001046'")).isEqualTo(1);
        assertThat(count("work_record WHERE kind = 'PR_REGISTERED'")).isZero();
    }

    @Test
    void recoversWhenErpRegisteredButTheResponseIsUnreadable() {
        ADAPTER.brokenPrResponse = true;
        assertThat(submit(key(), 1).status()).isEqualTo(202);
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("RESULT_WAIT");
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("REGISTERED");
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(1);
    }

    @Test
    void checksOriginalKeyAfterLostResponseWithoutSendingTwice() {
        ADAPTER.losePrResponse = true;
        ADAPTER.partialPrLookup = true;
        String originalKey = key();
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("RESULT_WAIT");
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(count("work_record WHERE kind = 'PR_REGISTERED'")).isZero();
        assertThat(ADAPTER.count("GET", "/erp/v1/purchase-requests")).isEqualTo(2);

        ADAPTER.partialPrLookup = false;
        var recovered = read(PR + "/submission");
        assertThat(recovered.data().path("status").asString()).isEqualTo("REGISTERED");
        assertThat(recovered.data().path("erpDocStatus").asString()).isEqualTo("Approved");
        assertThat(ADAPTER.count("GET", "/erp/v1/purchase-requests/0010001046")).isEqualTo(1);
        assertThat(value("SELECT buyer_emp_no FROM venfit.purchase_request")).isEqualTo("P20101");
        assertThat(count("task_run WHERE task = 'PUBLISH'")).isEqualTo(1);
        assertThat(recovered.data().path("lines").get(0).path("purchaseRequestLineId").asString())
                .isEqualTo(LINE);
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(1);
        assertThat(
                        ADAPTER.calls.stream()
                                .filter(call -> call.method().equals("GET"))
                                .findFirst()
                                .orElseThrow()
                                .token())
                .isEqualTo("token-M20101");
    }

    @Test
    void sendsTheOriginalKeyAgainWhenErpHasNoRecord() {
        String posts = "/erp/v1/purchase-requests";
        ADAPTER.losePrRequest = true;
        String originalKey = key();
        var first = submit(originalKey, 1);
        assertThat(first.status()).isEqualTo(202);
        ADAPTER.losePrRequest = false;
        // U-018은 조회만 한다.
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("RESULT_WAIT");
        assertThat(ADAPTER.count("POST", posts)).isEqualTo(1);
        assertThat(submit(key(), 1).code()).isEqualTo("VERSION_MISMATCH");

        ADAPTER.prLookupDown = true;
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("POST", posts)).isEqualTo(1);
        ADAPTER.prLookupDown = false;

        // 다시 보낸 요청이 거절돼도 처음 요청의 결과는 모른다. 새 키를 받지 않는다.
        ADAPTER.refusePrToken = true;
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("RESULT_WAIT");
        ADAPTER.refusePrToken = false;
        ADAPTER.rejectPr = true;
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("RESULT_WAIT");
        ADAPTER.rejectPr = false;
        assertThat(count("execution WHERE status = 'UNKNOWN'")).isEqualTo(1);
        assertThat(submit(key(), 1).code()).isEqualTo("VERSION_MISMATCH");

        assertThat(submit(originalKey, 1).data()).isEqualTo(first.data());
        assertThat(value("SELECT buyer_emp_no FROM venfit.purchase_request")).isEqualTo("P20101");
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("REGISTERED");
        assertThat(ADAPTER.registeredPrKey).isEqualTo(originalKey);
        long sent = ADAPTER.count("POST", posts);
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("POST", posts)).isEqualTo(sent);
        assertThat(count("work_record WHERE kind = 'PR_REGISTERED'")).isEqualTo(1);
        assertThat(count("task_run WHERE task = 'PUBLISH'")).isEqualTo(1);
    }

    @Test
    void sendsAgainOnlyAfterTheFirstCallMustHaveEnded() {
        ADAPTER.losePrRequest = true;
        String originalKey = key();
        submit(originalKey, 1);
        // 호출 중에 서버가 꺼진 상태
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'SUBMITTING', confirmed_at = now() - interval '4 minutes'")
                .update();
        jdbc.sql("UPDATE venfit.execution SET status = 'STARTED'").update();
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(1);
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("SUBMITTING");

        jdbc.sql("UPDATE venfit.purchase_request SET confirmed_at = now() - interval '6 minutes'")
                .update();
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("SUBMITTING");
        assertThat(submit(key(), 1).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(1);

        ADAPTER.prLookupDown = true;
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(1);
        ADAPTER.prLookupDown = false;

        // 다시 보낸 요청도 실패하면 결과를 모르는 등록으로 남는다.
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isEqualTo(2);
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("RESULT_WAIT");
        assertThat(count("execution WHERE status = 'UNKNOWN'")).isEqualTo(1);

        ADAPTER.losePrRequest = false;
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("REGISTERED");
        assertThat(ADAPTER.registeredPrKey).isEqualTo(originalKey);
        assertThat(count("work_record WHERE kind = 'PR_REGISTERED'")).isEqualTo(1);
    }

    @Test
    void tellsTheCallerWhenErpForbidsTheFirstSubmission() {
        ADAPTER.forbidden.add("M20101-write");
        var refused = submit(key(), 1);
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.code()).isEqualTo("ERP_FORBIDDEN");
        var saved = read(PR + "/submission").data();
        assertThat(saved.path("status").asString()).isEqualTo("CORRECTION_WAIT");
        assertThat(saved.path("rejectReason").asString()).isNotBlank();
        assertThat(count("execution WHERE status = 'REJECTED'")).isEqualTo(1);
    }

    @Test
    void preservesRejectedDraftAndChecksOwnerAndRequiredValues() {
        login("M99999", Role.REQUESTER);
        assertThat(submit(key(), 1).status()).isEqualTo(404);
        login("P99999", Role.BUYER);
        assertThat(read(RECOMMENDATION).status()).isEqualTo(404);

        login("M20101", Role.REQUESTER);
        assertThat(submit(key(), 2).code()).isEqualTo("VERSION_MISMATCH");
        jdbc.sql("UPDATE venfit.purchase_request_line SET erp_qty = NULL").update();
        assertThat(submit(key(), 1).code()).isEqualTo("MISSING_REQUIRED");
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isZero();

        jdbc.sql("UPDATE venfit.purchase_request_line SET erp_qty = 2").update();
        jdbc.sql("UPDATE venfit.purchase_request_line SET reconfirm_fields = '{requestedQty}'")
                .update();
        assertThat(submit(key(), 1).code()).isEqualTo("MISSING_REQUIRED");
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isZero();

        jdbc.sql("UPDATE venfit.purchase_request_line SET reconfirm_fields = '{}'").update();
        ADAPTER.rejectPr = true;
        assertThat(submit(key(), 1).status()).isEqualTo(202);
        var rejected = read(PR + "/submission");
        assertThat(rejected.data().path("status").asString()).isEqualTo("CORRECTION_WAIT");
        assertThat(rejected.data().path("rejectReason").asString()).isNotBlank();
        assertThat(submit(key(), 1).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(rejected.data().path("lines").size()).isZero();
        assertThat(ADAPTER.count("GET", "/erp/v1/purchase-requests")).isZero();
    }

    @Test
    void refusesCompleteLineThatIsNotReady() {
        jdbc.sql("UPDATE venfit.purchase_request_line SET line_status = 'QTY_HOLD'").update();
        String line =
                value("SELECT purchase_request_line_id::text FROM venfit.purchase_request_line");

        var refused = submit(key(), 1);

        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.code()).isEqualTo("MISSING_REQUIRED");
        assertThat(refused.body().path("error").path("details").toString())
                .isEqualTo("[{\"field\":\"erpItemCode\",\"lineId\":\"" + line + "\"}]");
    }

    @Test
    void registersLineWhoseItemNeedsNoSpecs() {
        jdbc.sql("UPDATE venfit.purchase_request_line SET specs = NULL, missing_fields = NULL")
                .update();

        assertThat(submit(key(), 1).status()).isEqualTo(202);

        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("REGISTERED");
    }

    /** T-03이 답변 대기로 만든 초안은 최신 버전이면 버전이 아니라 모자란 정보로 거절한다. */
    @Test
    void draftSavedWithUnansweredFieldsIsRefusedForWhatIsMissing() {
        UUID run = chatRun();
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET missing_fields = '{specs}', specs = '{\"specList\":[{\"specName\":\"재질\",\"categorical\":\"황동\"}]}'")
                .update();
        String line =
                value("SELECT purchase_request_line_id::text FROM venfit.purchase_request_line");
        var invalid =
                saveDraft(
                        run,
                        1,
                        "\"purchaseRequestLineId\":\"%s\",\"requestedQty\":-1,\"missingFields\":[]"
                                .formatted(line));
        assertThat(invalid.body().path("error").path("details").toString())
                .isEqualTo("[{\"field\":\"requestedQty\",\"lineId\":\"" + line + "\"}]");
        assertThat(saveDraft(run, 1, "\"itemName\":\"다른 품목\",\"missingFields\":[]").status())
                .isEqualTo(200);
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("ANSWER_WAIT");
        var refused = submit(key(), 2);
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.code()).isEqualTo("MISSING_REQUIRED");
        assertThat(refused.body().path("error").path("details").valueStream())
                .allMatch(d -> d.path("lineId").asString().equals(line))
                .extracting(d -> d.path("field").asString())
                .containsExactly("erpItemCode", "specs", "requestedQty", "requestedUom");
        assertThat(submit(key(), 1).code()).isEqualTo("VERSION_MISMATCH");
        String marks =
                "SELECT missing_fields::text || reconfirm_fields::text FROM venfit.purchase_request_line";
        assertThat(value(marks)).isEqualTo("{erpItemCode}{specs,requestedQty,requestedUom}");
        // 재확인이 풀리면서 규격이 빠졌다고 받으면 누락으로 남아 계속 막는다
        assertThat(
                        saveDraft(
                                        run,
                                        2,
                                        "\"requestedQty\":77,\"requestedUom\":\"다른 단위\",\"specs\":{\"specList\":[{\"specName\":\"재질\",\"categorical\":\"청동\"}]},\"missingFields\":[\"specs\"]")
                                .status())
                .isEqualTo(200);
        assertThat(value(marks)).isEqualTo("{specs,erpItemCode}{}");
        assertThat(submit(key(), 3).code()).isEqualTo("MISSING_REQUIRED");
        // 품목이 다시 확정돼도 누락이나 재확인이 남으면 제출하지 않는다
        for (String left : List.of("missing_fields", "reconfirm_fields")) {
            jdbc.sql(
                            "UPDATE venfit.purchase_request_line SET line_status = 'READY', erp_item_code = 'M8-1', erp_qty = 2, erp_uom = 'EA', missing_fields = '{}', reconfirm_fields = '{}'")
                    .update();
            jdbc.sql("UPDATE venfit.purchase_request_line SET " + left + " = '{specs}'").update();
            jdbc.sql("UPDATE venfit.purchase_request SET status = 'CONFIRM_WAIT'").update();
            assertThat(submit(key(), 3).code()).as(left).isEqualTo("MISSING_REQUIRED");
        }
        // 다른 상태는 그대로 버전 불일치로 답한다
        jdbc.sql("UPDATE venfit.purchase_request SET status = 'DRAFTING'").update();
        assertThat(submit(key(), 3).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests")).isZero();
    }

    private UUID chatRun() {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, actor, purchase_request_id)
                        SELECT tenant_id, 'CHAT_TURN', 'race', 'CHAT', 'RUNNING', requester_emp_no, purchase_request_id FROM venfit.purchase_request
                        RETURNING task_run_id
                        """)
                .query(UUID.class)
                .single();
    }

    /** U-017과 초안을 고치는 API(T-03, U-012)가 같은 초안을 동시에 잡으면 먼저 잠근 쪽만 통과한다. */
    @ParameterizedTest
    @CsvSource({"true,false", "false,false", "true,true", "false,true"})
    void onlyOneOfSubmitAndDraftChangePasses(boolean submitFirst, boolean delete) {
        if (delete) {
            jdbc.sql(
                            """
                            INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, item_name, erp_item_code, specs,
                                erp_qty, erp_uom, requested_delivery_date, line_status)
                            SELECT tenant_id, purchase_request_id, 2, raw_text, item_name, erp_item_code, specs, erp_qty, erp_uom, requested_delivery_date, line_status
                            FROM venfit.purchase_request_line
                            """)
                    .update();
        }
        UUID run = chatRun();
        var replies =
                new TransactionTemplate(transactions)
                        .execute(tx -> {
                            jdbc.sql("SELECT 1 FROM venfit.purchase_request FOR UPDATE")
                                    .query(Integer.class)
                                    .single();
                            var submit = submitFirst ? async(() -> submit(key(), 1)) : null;
                            waitForLocks(submitFirst ? 1 : 0);
                            var save =
                                    async(() ->
                                            delete
                                                    ? deleteLine()
                                                    : saveDraft(
                                                            run,
                                                            1,
                                                            "\"requestedQty\":5,\"missingFields\":[]"));
                            waitForLocks(submitFirst ? 2 : 1);
                            if (submit == null) {
                                submit = async(() -> submit(key(), 1));
                                waitForLocks(2);
                            }
                            return List.of(submit, save);
                        });
        Reply submitted = replies.get(0).join();
        Reply saved = replies.get(1).join();
        if (submitFirst) {
            assertThat(submitted.status()).isEqualTo(202);
            assertThat(saved.code()).isEqualTo("DRAFT_NOT_EDITABLE");
        } else {
            assertThat(saved.status()).isEqualTo(200);
            assertThat(submitted.code()).isEqualTo("VERSION_MISMATCH");
        }
        assertThat(
                        count(
                                delete
                                        ? "purchase_request_line WHERE closed_at IS NOT NULL"
                                        : "purchase_request_line WHERE requested_qty = 5"))
                .isEqualTo(submitFirst ? 0 : 1);
        assertThat(ADAPTER.count("POST", "/erp/v1/purchase-requests"))
                .isEqualTo(submitFirst ? 1 : 0);
    }

    private static final String POSTS = "/erp/v1/purchase-requests";

    private Reply cancel(String body) {
        return call(post(PR + "/cancel").contentType("application/json").content(body));
    }

    private String status() {
        return value("SELECT status FROM venfit.purchase_request");
    }

    /** 제출하지 않은 것은 바로 취소하고, 다시 취소해도 기록은 하나다. */
    @ParameterizedTest
    @ValueSource(strings = {"DRAFTING", "ANSWER_WAIT", "CONFIRM_WAIT"})
    void cancelsADraftThatWasNotSubmitted(String status) {
        jdbc.sql("UPDATE venfit.purchase_request SET status = ?").param(status).update();
        assertThat(cancel("{\"reason\":\"a\\u0000\"}").code()).isEqualTo("VALIDATION_FAILED");
        login("M20102", Role.REQUESTER);
        assertThat(cancel("{}").status()).isEqualTo(404);
        login("M20101", Role.BUYER);
        assertThat(cancel("{}").status()).isEqualTo(403);
        assertThat(status()).isEqualTo(status);

        login("M20101", Role.REQUESTER);
        assertThat(cancel("{\"reason\":\"중복 요청\"}").data())
                .hasToString("{\"status\":\"CANCELLED\"}");
        assertThat(call(post(PR + "/cancel")).data()).hasToString("{\"status\":\"CANCELLED\"}");
        assertThat(count("purchase_request WHERE cancelled_at IS NOT NULL AND wait_kind IS NULL"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "work_record WHERE target_type = 'PURCHASE_REQUEST' AND to_status = 'CANCELLED' AND from_status = '"
                                        + status
                                        + "' AND detail ->> 'reason' = '중복 요청'"))
                .isEqualTo(1);
        assertThat(count("work_record WHERE to_status = 'CANCELLED'")).isEqualTo(1);
        assertThat(submit(key(), 1).code()).isEqualTo("DRAFT_NOT_EDITABLE");
        assertThat(ADAPTER.calls).isEmpty();
    }

    @Test
    void cancelsAnEmptyDraftAndKeepsItsReason() {
        String id =
                value(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status)
                        SELECT tenant_id, conversation_id, requester_emp_no, 'DRAFTING' FROM venfit.purchase_request
                        RETURNING purchase_request_id::text
                        """);
        String path = "/api/v1/purchase-requests/" + id + "/cancel";
        assertThat(
                        call(post(path)
                                        .contentType("application/json")
                                        .content("{\"reason\":\"중복 요청\"}"))
                                .data())
                .hasToString("{\"status\":\"CANCELLED\"}");
        assertThat(call(post(path)).data()).hasToString("{\"status\":\"CANCELLED\"}");
        assertThat(
                        count(
                                """
                                work_record WHERE purchase_request_id = '%s' AND target_id = purchase_request_id
                                  AND purchase_request_line_id IS NULL AND target_type = 'PURCHASE_REQUEST'
                                  AND kind = 'STATUS_CHANGED' AND from_status = 'DRAFTING' AND to_status = 'CANCELLED'
                                  AND detail ->> 'reason' = '중복 요청'
                                """
                                        .formatted(id)))
                .isEqualTo(1);
        assertThat(count("work_record WHERE to_status = 'CANCELLED'")).isEqualTo(1);
    }

    @Test
    void cancelsADraftThatErpRefused() {
        ADAPTER.rejectPr = true;
        submit(key(), 1);
        assertThat(status()).isEqualTo("CORRECTION_WAIT");
        assertThat(cancel("{}").data()).hasToString("{\"status\":\"CANCELLED\"}");
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("CANCELLED");
    }

    /** ERP 조회에 없어도 취소를 확정하지 않고, 다시 보내지도 않는다. */
    @Test
    void cancelOfAnUnknownResultStopsSendingAgain() {
        ADAPTER.losePrRequest = true;
        String originalKey = key();
        var submitted = submit(originalKey, 1);
        ADAPTER.losePrRequest = false;
        var accepted = cancel("{}");
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(accepted.data().path("status").asString()).isEqualTo("RESULT_WAIT");
        assertThat(accepted.data().path("executionId"))
                .isEqualTo(submitted.data().path("executionId"));
        assertThat(cancel("{}").data()).isEqualTo(accepted.data());
        assertThat(count("work_record WHERE detail ->> 'action' = 'CANCEL_REQUESTED'"))
                .isEqualTo(1);

        assertThat(submit(originalKey, 1).code()).isEqualTo("DRAFT_NOT_EDITABLE");
        assertThat(submit(key(), 1).code()).isEqualTo("DRAFT_NOT_EDITABLE");
        jdbc.sql("UPDATE venfit.purchase_request SET confirmed_at = now() - interval '1 day'")
                .update();
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("RESULT_WAIT");
        assertThat(count("purchase_request WHERE cancelled_at IS NOT NULL")).isZero();
        assertThat(ADAPTER.count("POST", POSTS)).isEqualTo(1);
    }

    /** 다시 보내기 전 조회하는 사이에 취소가 접수된다. */
    @Test
    void cancelDuringTheLookupStopsSendingAgain() {
        ADAPTER.losePrRequest = true;
        String originalKey = key();
        submit(originalKey, 1);
        ADAPTER.losePrRequest = false;
        ADAPTER.beforePr = () -> cancel("{}");
        assertThat(submit(originalKey, 1).code()).isEqualTo("DRAFT_NOT_EDITABLE");
        assertThat(status()).isEqualTo("RESULT_WAIT");
        assertThat(ADAPTER.count("GET", POSTS)).isEqualTo(1);
        assertThat(ADAPTER.count("POST", POSTS)).isEqualTo(1);
    }

    @Test
    void registrationDuringTheLookupStopsSendingAgain() {
        ADAPTER.losePrResponse = true;
        String originalKey = key();
        submit(originalKey, 1);
        ADAPTER.beforePr =
                () -> {
                    ADAPTER.beforePr = null;
                    assertThat(read(PR + "/submission").data().path("status").asString())
                            .isEqualTo("REGISTERED");
                    // 앞서 시작한 A-04에는 미발견 응답이 도착한다.
                    ADAPTER.registeredPrKey = null;
                };
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(status()).isEqualTo("REGISTERED");
        // A-04 두 번과 등록을 확정하며 부른 A-03
        assertThat(ADAPTER.count("GET", POSTS)).isEqualTo(3);
        assertThat(ADAPTER.count("POST", POSTS)).isEqualTo(1);
    }

    @Test
    void cancelDuringResendStaysPendingEvenIfTheFirstCallRejects() {
        String originalKey = key();
        var firstSent = new CompletableFuture<Void>();
        var firstReply = new CompletableFuture<Void>();
        var resendSent = new CompletableFuture<Void>();
        var resendReply = new CompletableFuture<Void>();
        ADAPTER.rejectPr = true;
        ADAPTER.beforePr =
                () -> {
                    firstSent.complete(null);
                    firstReply.orTimeout(10, TimeUnit.SECONDS).join();
                };
        var first = async(() -> submit(originalKey, 1));
        try {
            firstSent.orTimeout(10, TimeUnit.SECONDS).join();
            jdbc.sql(
                            "UPDATE venfit.purchase_request SET confirmed_at = now() - interval '6 minutes'")
                    .update();
            ADAPTER.beforePr =
                    () ->
                            ADAPTER.beforePr =
                                    () -> {
                                        resendSent.complete(null);
                                        resendReply.orTimeout(10, TimeUnit.SECONDS).join();
                                    };
            var retry = async(() -> submit(originalKey, 1));
            resendSent.orTimeout(10, TimeUnit.SECONDS).join();
            assertThat(cancel("{}").data().path("status").asString()).isEqualTo("RESULT_WAIT");
            firstReply.complete(null);
            assertThat(first.orTimeout(10, TimeUnit.SECONDS).join().status()).isEqualTo(202);
            assertThat(status()).isEqualTo("RESULT_WAIT");
            ADAPTER.rejectPr = false;
            resendReply.complete(null);
            assertThat(retry.orTimeout(10, TimeUnit.SECONDS).join().status()).isEqualTo(202);
        } finally {
            firstReply.complete(null);
            resendReply.complete(null);
        }
        assertThat(status()).isEqualTo("REGISTERED");
        assertThat(count("purchase_request WHERE cancelled_at IS NOT NULL")).isZero();
        assertThat(count("execution WHERE status = 'SUCCEEDED' AND retry_count = 1")).isEqualTo(1);
        assertThat(ADAPTER.count("POST", POSTS)).isEqualTo(2);
    }

    @Test
    void lateRegistrationWinsOverTheCancel() {
        ADAPTER.losePrResponse = true;
        ADAPTER.partialPrLookup = true;
        String originalKey = key();
        submit(originalKey, 1);
        assertThat(cancel("{}").data().path("status").asString()).isEqualTo("RESULT_WAIT");
        ADAPTER.partialPrLookup = false;
        assertThat(read(PR + "/submission").data().path("status").asString())
                .isEqualTo("REGISTERED");
        assertThat(cancel("{}").code()).isEqualTo("ALREADY_REGISTERED");
        assertThat(submit(originalKey, 1).status()).isEqualTo(202);
        assertThat(count("purchase_request WHERE cancelled_at IS NOT NULL")).isZero();
        assertThat(ADAPTER.count("POST", POSTS)).isEqualTo(1);
    }

    /** ERP가 처음 제출을 처리하는 사이에 취소가 접수된다. */
    @ParameterizedTest
    @CsvSource({
        "REJECTED, 202, CANCELLED",
        "TOKEN, 202, CANCELLED",
        "LOST, 202, RESULT_WAIT",
        "CREATED, 202, REGISTERED"
    })
    void cancelWaitsForTheResultOfTheSubmission(String result, int answer, String status) {
        ADAPTER.rejectPr = result.equals("REJECTED");
        ADAPTER.refusePrToken = result.equals("TOKEN");
        ADAPTER.losePrRequest = result.equals("LOST");
        var accepted = new CompletableFuture<Reply>();
        ADAPTER.beforePr = () -> accepted.complete(cancel("{}"));
        assertThat(submit(key(), 1).status()).isEqualTo(answer);
        assertThat(accepted.join().data().path("status").asString()).isEqualTo("RESULT_WAIT");
        assertThat(status()).isEqualTo(status);
        assertThat(count("purchase_request WHERE cancelled_at IS NOT NULL"))
                .isEqualTo(status.equals("CANCELLED") ? 1 : 0);
        // 토큰을 거절당하면 ERP 클라이언트가 같은 호출 안에서 새 토큰으로 한 번 더 보낸다
        assertThat(ADAPTER.count("POST", POSTS)).isEqualTo(result.equals("TOKEN") ? 2 : 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void submitAndCancelAtTheSameTimeRunInOrder(boolean submitFirst) {
        Supplier<Reply> submit = () -> submit(key(), 1);
        Supplier<Reply> cancel = () -> cancel("{}");
        var replies =
                new TransactionTemplate(transactions)
                        .execute(tx -> {
                            jdbc.sql("SELECT 1 FROM venfit.purchase_request FOR UPDATE")
                                    .query(Integer.class)
                                    .single();
                            var first = async(submitFirst ? submit : cancel);
                            waitForLocks(1);
                            var second = async(submitFirst ? cancel : submit);
                            waitForLocks(2);
                            return List.of(first, second);
                        });
        Reply first = replies.get(0).join();
        Reply second = replies.get(1).join();
        if (submitFirst) {
            assertThat(first.status()).isEqualTo(202);
            assertThat(second.data().path("status").asString()).isEqualTo("RESULT_WAIT");
            assertThat(status()).isEqualTo("REGISTERED");
        } else {
            assertThat(first.data().path("status").asString()).isEqualTo("CANCELLED");
            assertThat(second.code()).isEqualTo("DRAFT_NOT_EDITABLE");
            assertThat(status()).isEqualTo("CANCELLED");
        }
        assertThat(ADAPTER.count("POST", POSTS)).isEqualTo(submitFirst ? 1 : 0);
    }

    private static CompletableFuture<Reply> async(Supplier<Reply> call) {
        return CompletableFuture.supplyAsync(call);
    }

    private void waitForLocks(int waiting) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (locksWaiting() < waiting) {
            assertThat(System.nanoTime()).as("잠금을 기다리는 요청 " + waiting + "건").isLessThan(end);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    private int locksWaiting() {
        // 트랜잭션 안에서는 접속 목록이 처음 읽은 때로 고정돼 새 연결이 보이지 않는다
        jdbc.sql("SELECT pg_stat_clear_snapshot()::text").query(String.class).list();
        return jdbc.sql(
                        "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()")
                .query(Integer.class)
                .single();
    }

    private Reply saveDraft(UUID run, int version, String change) {
        String id = PR.substring(PR.lastIndexOf('/') + 1);
        return call(
                put("/tools/v1/purchase-requests/" + id + "/draft")
                        .requestAttr(ToolRun.NAME, new ToolRun(run, "CHAT", "M20101"))
                        .header("X-Pr-Id", id)
                        .header(
                                "X-Pr-Line-Id",
                                value(
                                        "SELECT purchase_request_line_id::text FROM venfit.purchase_request_line"))
                        .header("If-Match", version)
                        .contentType("application/json")
                        .content(
                                "{\"versionNo\":"
                                        + version
                                        + ",\"lines\":[{\"lineNo\":1,\"rawText\":\"x\","
                                        + change
                                        + "}]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"REGISTERED", "REJECTED", "FORBIDDEN", "REFUSED_TOKEN", "LOST"})
    void recordsAndLogsHaveNoTokenOrPrice(String outcome, CapturedOutput output) {
        // 거절 사유는 그대로 저장한다. 어댑터가 실제로 주는 고정 문구를 쓴다.
        ADAPTER.errorMessage =
                switch (outcome) {
                    case "REJECTED" -> "요청 값을 확인해 주세요.";
                    case "FORBIDDEN" -> "ERP 권한이 없습니다.";
                    case "REFUSED_TOKEN" -> "유효한 ERP 토큰이 필요합니다.";
                    default -> "ERP 응답을 확인하지 못했습니다.";
                };
        ADAPTER.rejectPr = outcome.equals("REJECTED");
        ADAPTER.refusePrToken = outcome.equals("REFUSED_TOKEN");
        ADAPTER.losePrResponse = outcome.equals("LOST");
        ADAPTER.prLookupDown = outcome.equals("LOST");
        if (outcome.equals("FORBIDDEN")) {
            ADAPTER.forbidden.add("M20101-write");
        }
        String key = key();
        submit(key, 1);
        String status =
                switch (outcome) {
                    case "REGISTERED" -> "SUCCEEDED";
                    case "REFUSED_TOKEN" -> "NOT_PROCESSED";
                    case "LOST" -> "UNKNOWN";
                    default -> "REJECTED";
                };
        assertThat(value("SELECT status FROM venfit.execution")).isEqualTo(status);
        // 업무 기록과 작업 실행 기록은 등록이 끝나야 생긴다.
        String[] all = {"work_record", "execution", "task_run"};
        ExposureTests.assertNotRecorded(
                jdbc, output, outcome.equals("REGISTERED") ? all : new String[] {"execution"});

        // 응답을 잃은 등록은 조회가 실패할 때와 찾았을 때도 기록과 로그를 남긴다.
        if (outcome.equals("LOST")) {
            submit(key, 1);
            ADAPTER.prLookupDown = false;
            read(PR + "/submission");
            assertThat(count("work_record WHERE kind = 'PR_REGISTERED'")).isEqualTo(1);
            ExposureTests.assertNotRecorded(jdbc, output, all);
        }
    }

    private Reply deleteLine() {
        return call(delete(PR + "/lines/" + LINE).header("If-Match", "1"));
    }

    private Reply submit(String key, int version) {
        return write(PR + "/submit", key, Map.of("confirmedVersionNo", version));
    }

    private void completeMockRecommendation() {
        jdbc.sql(
                        """
                        UPDATE venfit.eval_run SET status = 'DONE', result = 'RECOMMENDED', completed_at = now(), shown_rounds = 1,
                            criteria = '[{"criterionKey":"spec","criterionSource":"PR_EXTRA","isRequired":true}]'
                        """)
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.eval_candidate SET shown_round = 1, item_match = '{"matchedSpecCount":1,"totalSpecCount":1}'
                        WHERE vendor_id = 1014
                        """)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_judgment (tenant_id, eval_candidate_id, criterion_key, round, verdict, judged_by,
                            reason, is_final)
                        SELECT tenant_id, eval_candidate_id, 'spec', 'CODE', 'MET', 'CODE', '가상 규격 확인', true
                        FROM venfit.eval_candidate WHERE vendor_id = 1014
                        """)
                .update();
    }
}
