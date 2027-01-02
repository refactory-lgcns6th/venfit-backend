package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** U-079, T-20, U-080과 단가 인하 메일의 발송 */
class LegalReviewTests extends NegotiationApiTest {

    private static final String TITLE = "시험용 하도급법";

    @Autowired TransactionTemplate tx;

    private String target;
    private Draft mail;
    private String article;
    private ToolRun reviewRun;

    @BeforeEach
    void writePriceCutMail() {
        target = target(190000);
        mail = mail(writeMail(target, "단가 인하를 부탁드립니다."));
        article = chunk(true);
    }

    // 공통 시드는 이 표를 비우지 않는다.
    @AfterEach
    void removeChunks() {
        jdbc.sql("DELETE FROM venfit.legal_chunk WHERE doc_title = ?").param(TITLE).update();
    }

    @Test
    void acceptedReviewIsShownWithStoredSourcesAndTheMailIsSent() {
        String key = key();
        var requested = request(mail, key);
        assertThat(requested.status()).isEqualTo(202);
        assertThat(request(mail, key).data()).isEqualTo(requested.data());
        assertThat(write(path(mail), key, body(mail.versionNo(), "x")).code())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(value("SELECT payload FROM venfit.task_run WHERE task = 'LEGAL_REVIEW'"))
                .contains(mail.draftId(), mail.hash());
        assertThat(draftStatus("NEGOTIATION_MAIL")).isEqualTo("LEGAL_REVIEW");
        assertThat(approve(mail, key()).code()).isEqualTo("LEGAL_REVIEW_REQUIRED");

        var saved = save(mail, "CAUTION", article);
        assertThat(saved.data().path("requiresRiskAck").asBoolean()).isFalse();
        assertThat(save(mail, "CAUTION", article).data()).isEqualTo(saved.data());
        assertThat(save(mail, "OK", article).code()).isEqualTo("VERSION_MISMATCH");
        var review = shown(mail).path("legalReview");
        assertThat(review.path("reviewRating").asString()).isEqualTo("CAUTION");
        var ref = review.path("legalRefs").get(0);
        assertThat(ref.path("excerpt").asString()).isEqualTo("부당한 대금 결정 금지");
        assertThat(ref.path("effectiveDate").asString()).isEqualTo("2026-01-01");
        assertThat(ref.propertyNames())
                .containsExactlyInAnyOrder(
                        "legalChunkId",
                        "articleNo",
                        "docTitle",
                        "docVersion",
                        "effectiveDate",
                        "sourceUrl",
                        "excerpt");
        assertThat(review.path("facts").toString())
                .contains("196000.00", "190000.00")
                .doesNotContain("208000", "202000");
        assertThat(acknowledge(mail, null).code()).isEqualTo("VERSION_MISMATCH");

        assertThat(approve(mail, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(request(mail, key()).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(
                        count(
                                "work_record WHERE detail::text LIKE '%검토 사유%' OR detail::text LIKE '%190000%'"))
                .isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyTheLatestRequestCanSaveItsReview(boolean olderRepliesFirst) {
        var older =
                tx.execute(status -> {
                    // 두 번째 요청의 트랜잭션을 먼저 시작한다.
                    jdbc.sql("SELECT 1").query(Integer.class).single();
                    var first = CompletableFuture.supplyAsync(() -> request(mail, key())).join();
                    assertThat(first.status()).isEqualTo(202);
                    var firstRun = reviewRun;
                    assertThat(request(mail, key()).status()).isEqualTo(202);
                    return firstRun;
                });

        if (olderRepliesFirst) {
            assertThat(save(older, mail, "OK", article).code()).isEqualTo("VERSION_MISMATCH");
            assertThat(shown(mail).path("legalReview").isNull()).isTrue();
        }
        var saved = save(mail, "RISK", article);
        assertThat(saved.status()).isEqualTo(200);
        if (!olderRepliesFirst) {
            assertThat(save(older, mail, "OK", article).code()).isEqualTo("VERSION_MISMATCH");
        }
        assertThat(save(older, mail, "RISK", article).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(save(mail, "RISK", article).data()).isEqualTo(saved.data());
        assertThat(shown(mail).path("legalReview").path("reviewRating").asString())
                .isEqualTo("RISK");
        assertThat(count("work_record WHERE actor = 'legal.review.save'")).isEqualTo(1);
        assertThat(approve(mail, key()).code()).isEqualTo("LEGAL_ACK_REQUIRED");
    }

    @Test
    void aFailedLatestRequestDoesNotRestoreThePreviousRun() {
        request(mail, key());
        var older = reviewRun;
        request(mail, key());
        jdbc.sql("UPDATE venfit.task_run SET status = 'FAILED' WHERE task_run_id = ?")
                .param(reviewRun.taskRunId())
                .update();

        assertThat(save(older, mail, "OK", article).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(shown(mail).path("legalReview").isNull()).isTrue();
        assertThat(approve(mail, key()).code()).isEqualTo("LEGAL_REVIEW_REQUIRED");
    }

    @Test
    void aReviewWithoutAUserRequestCanStillBeSaved() {
        jdbc.sql("UPDATE venfit.draft SET status = 'LEGAL_REVIEW' WHERE draft_id = ?::uuid")
                .param(mail.draftId())
                .update();
        var run = new ToolRun(UUID.randomUUID(), "CHAT", "P20101");

        assertThat(save(run, mail, "OK", article).status()).isEqualTo(200);
        assertThat(shown(mail).path("legalReview").path("reviewRating").asString()).isEqualTo("OK");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RISK", "UNDETERMINED"})
    void riskIsSentOnlyAfterTheBuyerReadsTheReason(String rating) {
        assertThat(acknowledge(mail, null).code()).isEqualTo("LEGAL_REVIEW_REQUIRED");
        request(mail, key());
        var saved = "RISK".equals(rating) ? save(mail, rating, article) : save(mail, rating);
        assertThat(saved.data().path("requiresRiskAck").asBoolean()).isTrue();
        assertThat(draftStatus("NEGOTIATION_MAIL")).isEqualTo("ACK_WAIT");
        assertThat(approve(mail, key()).code()).isEqualTo("LEGAL_ACK_REQUIRED");

        var acks =
                Stream.of("첫 메모", "다른 메모")
                        .map(n -> CompletableFuture.supplyAsync(() -> acknowledge(mail, n).data()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .distinct()
                        .toList();
        assertThat(acks).hasSize(1);
        assertThat(acks.getFirst().path("legalAckBy").asString()).isEqualTo("P20101");
        assertThat(ADAPTER.sends()).isEmpty();
        assertThat(shown(mail).path("legalReview").toString()).doesNotContain("메모");
        var tool = read("/tools/v1/mail-drafts/" + mail.draftId());
        assertThat(tool.data().path("legalReview").path("reviewRating").asString())
                .isEqualTo(rating);
        assertThat(tool.body().toString()).doesNotContain("메모");
        assertThat(count("draft_version WHERE legal_review ->> 'ackNote' LIKE '%메모'")).isEqualTo(1);
        assertThat(approve(mail, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void unsupportedRatingsAreRefused() {
        request(mail, key());
        String inactive = chunk(false);
        for (String rating : List.of("OK", "CAUTION", "RISK")) {
            assertThat(save(mail, rating).code()).isEqualTo("VALIDATION_FAILED");
            assertThat(save(mail, rating, article, inactive).code()).isEqualTo("VALIDATION_FAILED");
            assertThat(save(mail, rating, UUID.randomUUID().toString()).code())
                    .isEqualTo("VALIDATION_FAILED");
        }
        assertThat(save(mail, "SAFE", article).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(shown(mail).path("legalReview").isNull()).isTrue();
        assertThat(
                        call(post("/tools/v1/mail-drafts/" + mail.draftId() + "/legal-reviews")
                                        .requestAttr(ToolRun.NAME, reviewRun)
                                        .header("X-Pr-Line-Id", UUID.randomUUID().toString())
                                        .contentType("application/json")
                                        .content(
                                                json.writeValueAsString(
                                                        review(mail, "OK", article))))
                                .status())
                .isEqualTo(404);
    }

    @Test
    void anEditStartsTheReviewAgain() {
        request(mail, key());
        save(mail, "RISK", article);
        acknowledge(mail, null);
        var edited =
                call(
                        patch("/api/v1/mail-drafts/" + mail.draftId())
                                .header("If-Match", mail.hash())
                                .contentType("application/json")
                                .content(json.writeValueAsString(Map.of("body", "할인을 부탁드립니다."))));
        assertThat(edited.status()).isEqualTo(200);
        var shown = shown(mail);
        Draft next =
                new Draft(
                        vendor,
                        mail.draftId(),
                        2,
                        value(
                                "SELECT payload_hash FROM venfit.draft_version WHERE draft_id = '"
                                        + mail.draftId()
                                        + "' AND version_no = 2"));
        assertThat(shown.path("legalReview").isNull()).isTrue();
        assertThat(request(mail, key()).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(save(mail, "OK", article).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(acknowledge(mail, null).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(approve(next, key()).code()).isEqualTo("LEGAL_REVIEW_REQUIRED");
        request(next, key());
        assertThat(save(next, "OK", article).status()).isEqualTo(200);
        assertThat(approve(next, key()).status()).isEqualTo(202);
    }

    /** U-034. 단가 인하를 요청하는 메일은 법률 검토와 위험 확인이 끝나야 승인할 수 있다. */
    @Test
    void theMailWaitsForApprovalOnlyAfterTheReview() {
        String approvals = "/api/v1/approvals?type=NEGOTIATION_MAIL";
        assertThat(approve(mail, key()).code()).isEqualTo("LEGAL_REVIEW_REQUIRED");
        assertThat(read(approvals).data().size()).isZero();
        request(mail, key());
        save(mail, "RISK", article);
        assertThat(read(approvals).data().size()).isZero();
        acknowledge(mail, null);
        assertThat(read(approvals).data().path(0).path("draftId").asString())
                .isEqualTo(mail.draftId());
    }

    @Test
    void onlyTheOwnersPriceCutMailIsReviewed() {
        login("P99999", Role.BUYER);
        assertThat(request(mail, key()).status()).isEqualTo(404);
        assertThat(acknowledge(mail, null).status()).isEqualTo(404);
        login("P20101", Role.REQUESTER);
        assertThat(request(mail, key()).status()).isEqualTo(403);
        assertThat(acknowledge(mail, null).status()).isEqualTo(403);
        login("P20101", Role.BUYER);
        jdbc.sql(
                        "UPDATE venfit.draft_version SET price_cut_requested = false WHERE draft_id = ?::uuid")
                .param(mail.draftId())
                .update();
        assertThat(request(mail, key()).code()).isEqualTo("NO_PRICE_CUT_REQUEST");
        assertThat(count("task_run WHERE task = 'LEGAL_REVIEW'")).isZero();
    }

    private String chunk(boolean active) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.legal_chunk (doc_type, doc_title, doc_version, effective_date, source_url, article_no, content, embedding, is_active)
                        VALUES ('STATUTE', ?, '1', '2026-01-01', 'https://law.example/1', CASE WHEN ? THEN '제4조' ELSE '제5조' END, '부당한 대금 결정 금지', array_fill(0.1, ARRAY[1024])::vector, ?)
                        RETURNING legal_chunk_id::text\
                        """)
                .params(TITLE, active, active)
                .query(String.class)
                .single();
    }

    private static String path(Draft draft) {
        return "/api/v1/mail-drafts/" + draft.draftId() + "/legal-review";
    }

    private static Map<String, Object> body(int versionNo, String hash) {
        return new HashMap<>(Map.of("versionNo", versionNo, "payloadHash", hash));
    }

    private Reply request(Draft draft, String key) {
        var requested = write(path(draft), key, body(draft.versionNo(), draft.hash()));
        if (requested.status() == 202) {
            reviewRun =
                    new ToolRun(
                            UUID.fromString(requested.data().path("taskRunId").asString()),
                            "LEGAL_REVIEW",
                            "P20101");
        }
        return requested;
    }

    private Reply acknowledge(Draft draft, String note) {
        var body = body(draft.versionNo(), draft.hash());
        body.put("note", note);
        return write(path(draft) + "/acknowledge", null, body);
    }

    private static Map<String, Object> review(Draft draft, String rating, String... chunks) {
        var body = body(draft.versionNo(), draft.hash());
        body.put("reviewRating", rating);
        body.put("reasonText", "검토 사유");
        body.put("missingInfo", List.of("원가 자료"));
        body.put("legalRefs", Stream.of(chunks).map(c -> Map.of("legalChunkId", c)).toList());
        return body;
    }

    private Reply save(Draft draft, String rating, String... chunks) {
        return save(reviewRun, draft, rating, chunks);
    }

    private Reply save(ToolRun run, Draft draft, String rating, String... chunks) {
        return call(
                post("/tools/v1/mail-drafts/" + draft.draftId() + "/legal-reviews")
                        .requestAttr(ToolRun.NAME, run)
                        .header("X-Pr-Line-Id", toolLine)
                        .contentType("application/json")
                        .content(json.writeValueAsString(review(draft, rating, chunks))));
    }
}
