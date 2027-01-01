package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.Documents;
import com.venfit.backend.rfq.RfqApiTest;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

class ObservationTests extends RfqApiTest {

    private static final String EVAL = "10000000-0000-4000-8000-000000000021";
    private static final String URL = "https://example.test/catalog";
    private static final String TEXT = "연마 가공을 지원함";
    private static final String META = "/tools/v1/vendors/1014/meta?metaCodes=capability";

    private static HttpServer crawler;

    @Autowired Documents documents;

    private ToolRun run;
    private String storageRef;

    @DynamicPropertySource
    static void crawler(DynamicPropertyRegistry registry) throws IOException {
        crawler = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        crawler.start();
        registry.add(
                "spring.http.serviceclient.crawler.base-url",
                () -> "http://127.0.0.1:" + crawler.getAddress().getPort());
    }

    @AfterAll
    static void stopCrawler() {
        crawler.stop(0);
    }

    @BeforeEach
    void setupCollection() {
        jdbc.sql("UPDATE venfit.eval_run SET status = 'RANKING', criteria = '[]'").update();
        UUID taskId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, payload)
                                SELECT tenant_id, 'ERP_EVENT', gen_random_uuid()::text, 'VENDOR_RECOMMEND', 'RUNNING',
                                       purchase_request_line_id, 'SYSTEM', jsonb_build_object('evalRunId', eval_run_id)
                                FROM venfit.eval_run WHERE eval_run_id = ?::uuid RETURNING task_run_id
                                """)
                        .param(EVAL)
                        .query(UUID.class)
                        .single();
        run = new ToolRun(taskId, "VENDOR_RECOMMEND", "SYSTEM");
        jdbc.sql(
                        """
                        INSERT INTO venfit.collection_call (tenant_id, purchase_request_line_id, eval_run_id, request_id, request_body, call_no, calls_remaining)
                        SELECT tenant_id, purchase_request_line_id, eval_run_id, gen_random_uuid(), '{}', 1, 2
                        FROM venfit.eval_run WHERE eval_run_id = ?::uuid
                        """)
                .param(EVAL)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_collect_item (tenant_id, eval_run_id, vendor_id, meta_code, subject_ref, trigger, call_no, status)
                        SELECT tenant_id, eval_run_id, 1014, 'capability', '|42', 'AUTO', 1, 'UPDATING'
                        FROM venfit.eval_run WHERE eval_run_id = ?::uuid
                        """)
                .param(EVAL)
                .update();
        storageRef =
                documents.addWebPage(
                        URL,
                        ("<p>" + TEXT + "</p>").getBytes(StandardCharsets.UTF_8),
                        TEXT,
                        Instant.now());
    }

    @AfterEach
    void clearRefreshLock() {
        jdbc.sql(
                        "DELETE FROM venfit.vendor_refresh_lock WHERE vendor_id = 1014 AND owner_run_id = ?::uuid")
                .param(EVAL)
                .update();
    }

    @Test
    void reusesSavedEvidenceWithItsSubmittedDefinitionVersion() {
        Reply found = save(1014, key(), foundBody());
        assertThat(found.status()).isEqualTo(200);
        String evidence = found.data().path("evidenceId").asString();
        assertThat(found.data().path("vendorMetaId").asString()).isNotBlank();
        assertThat(count("vendor_meta WHERE meta_version = 7")).isEqualTo(1);
        var values = read(META + "&siteRef=42").data().path("values");
        assertThat(values.size()).isEqualTo(1);
        var value = values.path(0);
        assertThat(value.path("status").asString()).isEqualTo("CONFIRMED");
        assertThat(value.path("metaVersion").asInt()).isEqualTo(7);
        assertThat(value.path("validUntil").asString()).isEqualTo("2099-01-01");
        assertThat(value.path("evidenceRefs").path(0).path("origin").asString())
                .isEqualTo("CUSTOMER");
        assertThat(value.path("evidenceRefs").path(0).path("id").asString()).isEqualTo(evidence);
        assertThat(read(META + "&siteRef=43").data().path("values").isEmpty()).isTrue();
        assertThat(
                        jdbc.sql("SELECT reference_date::text FROM venfit.local_evidence")
                                .query(String.class)
                                .single())
                .isEqualTo("2026-12-01");

        evaluate("capability", evidence);
        assertThat(
                        jdbc.sql(
                                        "SELECT evidence_ref FROM venfit.eval_evidence WHERE source_kind = 'CUSTOMER'")
                                .query(String.class)
                                .single())
                .isEqualTo("CUSTOMER:" + evidence + "@7");
    }

    @Test
    void rejectsMissingOrInvalidDefinitionVersionForFoundResults() {
        var request = foundBody();
        request.remove("metaVersion");
        assertInvalidVersion(save(1014, key(), request));
        for (int version : List.of(0, -1)) {
            request.put("metaVersion", version);
            assertInvalidVersion(save(1014, key(), request));
        }
        assertThat(count("vendor_meta")).isZero();
    }

    private static void assertInvalidVersion(Reply reply) {
        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(reply.body().path("error").path("details").path(0).path("field").asString())
                .isEqualTo("metaVersion");
    }

    @Test
    void savedProductSpecListIsReadBackInMetaAndEvaluationDetails() {
        jdbc.sql("UPDATE venfit.eval_collect_item SET meta_code = 'product_spec'").update();
        var request = foundBody();
        var specs =
                List.of(
                        Map.of("name", "소재", "value", "황동"),
                        Map.of("name", "규격", "value", "25 mm"));
        request.put("metaCode", "product_spec");
        request.put("metaVersion", 3);
        request.put("value", specs);
        Reply found = save(1014, key(), request);
        assertThat(found.status()).isEqualTo(200);
        assertThat(count("vendor_meta WHERE meta_code = 'product_spec' AND meta_version = 3"))
                .isEqualTo(1);
        var values =
                read("/tools/v1/vendors/1014/meta?metaCodes=product_spec&siteRef=42")
                        .data()
                        .path("values");
        assertThat(values.size()).isEqualTo(1);
        assertThat(values.path(0).path("metaVersion").asInt()).isEqualTo(3);
        assertThat(values.path(0).path("value")).isEqualTo(json.valueToTree(specs));

        jdbc.sql(
                        """
                        UPDATE venfit.eval_run SET criteria = '[{"key": "SPEC_1", "source": "PR_EXTRA", "meta_code": "product_spec",
                            "importance": "REQUIRED", "value": {"specName": "규격", "value": 25, "unit": "mm"}}]'
                        """)
                .update();
        evaluate("SPEC_1", found.data().path("evidenceId").asString());
        var detail =
                read("/api/v1/purchase-request-lines/" + LINE + "/recommendation/vendors/1014")
                        .data();
        assertThat(detail.at("/specMatches/0/vendorValue/rawValue").asString()).isEqualTo("25 mm");
    }

    @Test
    void omitsExpiredObservationsAndMarksUnknownScope() {
        jdbc.sql("UPDATE venfit.eval_collect_item SET subject_ref = NULL").update();
        var request = foundBody();
        request.remove("siteRef");
        assertThat(save(1014, key(), request).status()).isEqualTo(200);
        var unknown = read(META + "&siteRef=42").data().path("values").path(0);
        assertThat(unknown.path("status").asString()).isEqualTo("SCOPE_UNKNOWN");
        assertThat(unknown.hasNonNull("siteRef")).isFalse();
        jdbc.sql("UPDATE venfit.vendor_meta SET valid_until = DATE '2000-01-01'").update();
        assertThat(read(META).data().path("values").isEmpty()).isTrue();
    }

    @Test
    void treatsLinkedListingAsTheSameModelWithoutRewritingTheStoredReference() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.product VALUES (373);
                        INSERT INTO common_mirror.listing (listing_id, source_id, source_listing_key)
                        VALUES (373, 900000001, 'observation-test');
                        INSERT INTO common_mirror.listing_item (listing_item_id, listing_id, product_id)
                        VALUES (374, 373, 373);
                        UPDATE venfit.eval_collect_item SET subject_ref = 'product:373|42';
                        """)
                .update();
        try {
            var request = foundBody();
            request.put("productModelRef", "listing_item:374");
            request.put("siteRef", "42");
            assertThat(save(1014, key(), request).status()).isEqualTo(200);
            assertThat(value("SELECT product_model_ref FROM venfit.vendor_meta"))
                    .isEqualTo("listing_item:374");
            assertThat(
                            read(META + "&productModelRef=product:373")
                                    .data()
                                    .path("values")
                                    .path(0)
                                    .path("productModelRef")
                                    .asString())
                    .isEqualTo("product:373");
        } finally {
            jdbc.sql(
                            """
                            DELETE FROM common_mirror.listing_item WHERE listing_item_id = 374;
                            DELETE FROM common_mirror.listing WHERE listing_id = 373;
                            DELETE FROM common_mirror.product WHERE product_id = 373;
                            """)
                    .update();
        }
    }

    @Test
    void savesEvidenceWithTheArchivedUrlAfterRedirect() {
        String requestedUrl = "http://example.test/old";
        byte[] crawlerReply =
                json.writeValueAsBytes(
                        Map.of(
                                "data",
                                Map.of(
                                        "url",
                                        URL,
                                        "content",
                                        TEXT.getBytes(StandardCharsets.UTF_8),
                                        "text",
                                        TEXT,
                                        "fetchedAt",
                                        Instant.now().toString())));
        crawler.createContext(
                "/crawler/v1/fetch",
                exchange -> {
                    try (exchange) {
                        exchange.getRequestBody().readAllBytes();
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, crawlerReply.length);
                        exchange.getResponseBody().write(crawlerReply);
                    }
                });
        var fetched = write("/tools/v1/web/fetch", null, Map.of("url", requestedUrl));
        assertThat(fetched.status()).isEqualTo(200);
        String excerpt =
                fetched.data()
                        .path("text")
                        .asString()
                        .lines()
                        .filter(TEXT::equals)
                        .findFirst()
                        .orElseThrow();

        var request = foundBody();
        request.put("sourceUrl", requestedUrl);
        request.put("storageRef", fetched.data().path("storageRef").asString());
        request.put("snippet", excerpt);
        var saved = save(1014, key(), request);
        assertThat(saved.status()).isEqualTo(200);
        assertThat(
                        jdbc.sql(
                                        "SELECT source_url FROM venfit.local_evidence WHERE evidence_id = ?")
                                .param(UUID.fromString(saved.data().path("evidenceId").asString()))
                                .query(String.class)
                                .single())
                .isEqualTo(URL);
    }

    @ParameterizedTest
    @CsvSource({
        "sourceUrl, , EVIDENCE_REQUIRED",
        "storageRef, , EVIDENCE_REQUIRED",
        "storageRef, quote-file, EVIDENCE_REQUIRED",
        "snippet, , EVIDENCE_REQUIRED",
        "snippet, '   ', EVIDENCE_REQUIRED",
        "snippet, 연마, EVIDENCE_REQUIRED",
        "snippet, 웹 자료 시작, EVIDENCE_REQUIRED",
        "metaCode, business_status, VALIDATION_FAILED",
        "callNo, , VALIDATION_FAILED"
    })
    void rejectsInvalidInput(String field, String value, String error) {
        var request = foundBody();
        request.put(field, value);
        Reply refused = save(1014, key(), request);
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.code()).isEqualTo(error);
        assertThat(count("local_evidence")).isZero();
    }

    @Test
    void rejectsNulCharactersButAcceptsTheSameTextWrittenOut() {
        var request = foundBody();
        request.put("value", Map.of("공정", List.of("연마\u0000")));
        Reply refused = save(1014, key(), request);
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(count("local_evidence")).isZero();

        request.put("value", "\\u0000");
        assertThat(save(1014, key(), request).status()).isEqualTo(200);
    }

    @Test
    void rejectsDocumentsFromAnotherTenant() {
        jdbc.sql("UPDATE venfit.raw_doc SET tenant_id = gen_random_uuid() WHERE storage_ref = ?")
                .param(storageRef)
                .update();
        assertThat(save(1014, key(), foundBody()).code()).isEqualTo("EVIDENCE_REQUIRED");
        assertThat(count("local_evidence")).isZero();
    }

    @Test
    void tiesResultToTheRequestedCallVendorCodeAndScope() {
        var request = foundBody();
        assertThat(save(1016, key(), request).status()).isEqualTo(404);
        request.put("callNo", 2);
        assertThat(save(1014, key(), request).status()).isEqualTo(404);
        request.put("callNo", 1);
        request.put("metaCode", "other");
        assertThat(save(1014, key(), request).status()).isEqualTo(404);
        request.put("metaCode", "capability");
        request.put("siteRef", "43");
        assertThat(save(1014, key(), request).status()).isEqualTo(404);
        assertThat(count("local_evidence")).isZero();
    }

    @Test
    void rejectsUnrelatedOrEndedEvaluation() {
        var request = foundBody();
        request.put("evalRunId", UUID.randomUUID());
        assertThat(save(1014, key(), request).status()).isEqualTo(404);
        request.put("evalRunId", EVAL);
        toolLine = UUID.randomUUID().toString();
        assertThat(save(1014, key(), request).status()).isEqualTo(404);
        toolLine = LINE;
        jdbc.sql("UPDATE venfit.eval_run SET status = 'DONE'").update();
        assertThat(save(1014, key(), request).status()).isEqualTo(403);
    }

    @Test
    void unresolvedOnlyChangesTheCollectionRecord() {
        var request =
                new HashMap<String, Object>(
                        Map.of(
                                "evalRunId",
                                EVAL,
                                "callNo",
                                1,
                                "metaCode",
                                "capability",
                                "siteRef",
                                "42",
                                "result",
                                "UNRESOLVED"));
        String key = key();
        assertThat(save(1014, key, request).status()).isEqualTo(422);
        request.put("unresolvedReason", "NO_RESULT");
        request.put("metaVersion", 0);
        assertInvalidVersion(save(1014, key, request));
        request.remove("metaVersion");
        Reply reply = save(1014, key, request);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.data().isEmpty()).isTrue();
        assertThat(save(1014, key, request).data()).isEqualTo(reply.data());
        assertThat(
                        jdbc.sql(
                                        "SELECT status || ':' || unresolved_reason FROM venfit.eval_collect_item")
                                .query(String.class)
                                .single())
                .isEqualTo("UNRESOLVED:NO_RESULT");
        assertThat(count("vendor_meta")).isZero();
        assertThat(count("local_evidence")).isZero();
    }

    @Test
    void releasesTheLockOnlyAfterTheFinalItemIsSaved() {
        lockVendor();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_collect_item
                            (tenant_id, eval_run_id, vendor_id, meta_code, subject_ref, trigger, call_no, status)
                        SELECT tenant_id, eval_run_id, vendor_id, 'other', subject_ref, trigger, call_no, status
                        FROM venfit.eval_collect_item WHERE meta_code = 'capability'
                        """)
                .update();
        assertThat(save(1014, key(), foundBody()).status()).isEqualTo(200);
        assertThat(refreshLocked()).isTrue();

        var last =
                Map.of(
                        "evalRunId", EVAL,
                        "callNo", 1,
                        "siteRef", "42",
                        "metaCode", "other",
                        "result", "UNRESOLVED",
                        "unresolvedReason", "NO_RESULT");
        assertThat(save(1014, key(), last).status()).isEqualTo(200);
        assertThat(refreshLocked()).isFalse();
    }

    @Test
    void rejectsWaitingItemsWithoutReleasingTheLock() {
        lockVendor();
        jdbc.sql("UPDATE venfit.eval_collect_item SET status = 'LOCK_WAITING'").update();
        assertThat(save(1014, key(), foundBody()).status()).isEqualTo(404);
        assertThat(value("SELECT status FROM venfit.eval_collect_item")).isEqualTo("LOCK_WAITING");
        assertThat(count("local_evidence")).isZero();
        assertThat(refreshLocked()).isTrue();
    }

    @Test
    void lateResultsDoNotReleaseTheNextCallsLock() {
        lockVendor();
        UUID nextOwner = UUID.randomUUID();
        jdbc.sql("UPDATE venfit.vendor_refresh_lock SET owner_token = ? WHERE vendor_id = 1014")
                .param(nextOwner)
                .update();
        assertThat(save(1014, key(), foundBody()).status()).isEqualTo(200);
        assertThat(refreshLocked()).isTrue();
        assertThat(
                        value(
                                "SELECT owner_token::text FROM venfit.vendor_refresh_lock WHERE vendor_id = 1014"))
                .isEqualTo(nextOwner.toString());
    }

    private void lockVendor() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.vendor_refresh_lock
                            (vendor_id, tenant_id, owner_run_id, owner_token, is_updating, lease_until)
                        SELECT 1014, tenant_id, eval_run_id, request_id, true, now() + interval '10 minutes'
                        FROM venfit.collection_call WHERE eval_run_id = ?::uuid AND call_no = 1
                        """)
                .param(EVAL)
                .update();
    }

    private boolean refreshLocked() {
        return jdbc.sql("SELECT is_updating FROM venfit.vendor_refresh_lock WHERE vendor_id = 1014")
                .query(Boolean.class)
                .single();
    }

    @Test
    void simultaneousRetriesReturnOneSavedResult() throws Exception {
        String key = key();
        var request = foundBody();
        var first = CompletableFuture.supplyAsync(() -> save(1014, key, request));
        var second = CompletableFuture.supplyAsync(() -> save(1014, key, request));
        Reply saved = first.get(10, TimeUnit.SECONDS);
        assertThat(saved.status()).isEqualTo(200);
        assertThat(second.get(10, TimeUnit.SECONDS).data()).isEqualTo(saved.data());
        assertThat(count("vendor_meta")).isEqualTo(1);
        assertThat(count("local_evidence")).isEqualTo(1);
        assertThat(
                        value(
                                """
                                SELECT from_status || ':' || to_status || ':' || detail::text
                                FROM venfit.work_record WHERE target_type = 'EVAL_COLLECT_ITEM'
                                """))
                .startsWith("UPDATING:FOUND:")
                .contains(saved.data().path("evidenceId").asString())
                .doesNotContain(TEXT, URL, storageRef);
        request.put("metaVersion", 8);
        Reply conflict = save(1014, key, request);
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        request.put("metaVersion", 7);
        request.put("value", "다른 값");
        assertThat(save(1014, key, request).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
    }

    /** T-13: 저장한 근거로 조건 하나를 충족으로 판정한다 */
    private void evaluate(String criterion, String evidence) {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.business_status
                            (business_status_id, evidence_id, registration_no, status_name, checked_at)
                        VALUES (373, 900000001, '0000001014', '계속사업자', now())
                        """)
                .update();
        try {
            var evaluation =
                    Map.of(
                            "status",
                            "RECOMMENDABLE",
                            "erpTradingStatus",
                            "TRADABLE",
                            "rank",
                            1,
                            "reason",
                            "공정 가능",
                            "reasonEvidenceIds",
                            List.of(evidence),
                            "specMatch",
                            "VERIFIED",
                            "itemMatch",
                            Map.of(
                                    "matchedSpecCount",
                                    1,
                                    "totalSpecCount",
                                    1,
                                    "matches",
                                    List.of()),
                            "judgments",
                            List.of(
                                    Map.of(
                                            "criterionKey",
                                            criterion,
                                            "round",
                                            "FIRST",
                                            "isRequired",
                                            true,
                                            "verdict",
                                            "MET",
                                            "judgedBy",
                                            "LLM",
                                            "reason",
                                            "공정 가능",
                                            "appliesTo",
                                            Map.of("siteRef", "42"),
                                            "evidenceIds",
                                            List.of(evidence))));
            var request =
                    put("/tools/v1/eval-runs/" + EVAL + "/vendors/1014")
                            .header("X-Pr-Line-Id", LINE)
                            .requestAttr(ToolRun.NAME, run)
                            .contentType("application/json")
                            .content(json.writeValueAsString(evaluation));
            assertThat(call(request).status()).isEqualTo(200);
        } finally {
            jdbc.sql("DELETE FROM common_mirror.business_status WHERE business_status_id = 373")
                    .update();
        }
    }

    private Map<String, Object> foundBody() {
        return new HashMap<>(
                Map.ofEntries(
                        Map.entry("evalRunId", EVAL),
                        Map.entry("callNo", 1),
                        Map.entry("metaCode", "capability"),
                        Map.entry("metaVersion", 7),
                        Map.entry("siteRef", "42"),
                        Map.entry("validUntil", "2099-01-01"),
                        Map.entry("result", "FOUND"),
                        Map.entry("value", "연마"),
                        Map.entry("referenceDate", "2026-12-01"),
                        Map.entry("sourceUrl", URL),
                        Map.entry("storageRef", storageRef),
                        Map.entry("snippet", TEXT)));
    }

    private Reply save(long vendor, String key, Object body) {
        return call(
                post("/tools/v1/vendors/" + vendor + "/observations")
                        .header("X-Pr-Line-Id", toolLine)
                        .header("Idempotency-Key", key)
                        .requestAttr(ToolRun.NAME, run)
                        .contentType("application/json")
                        .content(json.writeValueAsString(body)));
    }
}
