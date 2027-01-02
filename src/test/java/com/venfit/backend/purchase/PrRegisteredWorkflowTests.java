package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;
import tools.jackson.databind.json.JsonMapper;

class PrRegisteredWorkflowTests extends RfqApiTest {

    private static final String PR =
            "/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001";

    @Autowired Access access;
    @Autowired Tasks tasks;
    @Autowired PlatformTransactionManager transactions;

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "P20101")
    void registrationPublishesAndRegistersTheRecommendationOnce(String buyer) {
        // 등록 전 초안에서 지운 행은 ERP에 없다
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status, closed_at, closed_reason)
                        SELECT tenant_id, purchase_request_id, 9, 'x', 'NEEDS_ANSWER', now(), 'LINE_DELETED' FROM venfit.purchase_request\
                        """)
                .update();
        ADAPTER.buyerEmpNo = buyer;
        submitDraft();
        String envelope = value("SELECT payload::text FROM venfit.task_run WHERE task = 'PUBLISH'");
        assertThat(json.readTree(envelope).path("eventId").asString()).isNotBlank();
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        var workflow =
                                new PrRegisteredWorkflow(
                                        access, jdbc, tasks, transactions, json, sqs, url, "VDF");
                        workflow.publish();
                        assertThat(count("task_run WHERE task = 'PUBLISH' AND status = 'DONE'"))
                                .isEqualTo(1);
                        workflow.consume();
                        assertThat(count("eval_run WHERE trigger = 'PR_REGISTERED'")).isEqualTo(1);
                        assertThat(
                                        count(
                                                "conversation WHERE session_key = '0010001046-00001' AND emp_no = 'P20101'"))
                                .isEqualTo(buyer == null ? 0 : 1);
                        assertThat(count("conversation WHERE channel = 'BUYER'"))
                                .isEqualTo(buyer == null ? 0 : 1);
                        assertThat(
                                        count(
                                                "task_run t JOIN venfit.eval_run e ON t.payload ->> 'evalRunId' = e.eval_run_id::text WHERE t.task = 'VENDOR_RECOMMEND' AND t.status = 'PENDING'"))
                                .isEqualTo(1);

                        sqs.sendMessage(
                                SendMessageRequest.builder()
                                        .queueUrl(url)
                                        .messageBody(envelope)
                                        .build());
                        workflow.consume();
                        workflow.publish();
                        assertThat(count("task_run WHERE task = 'VENDOR_RECOMMEND'")).isEqualTo(1);
                        assertThat(count("eval_run")).isEqualTo(1);
                        assertThat(count("notification")).isEqualTo(buyer == null ? 0 : 1);
                    });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"FILL_FIRST", "EVENT_FIRST", "TOGETHER"})
    void lateBuyerGetsOneConversationWhateverTheEventOrder(String order) {
        ADAPTER.buyerEmpNo = null;
        submitDraft();
        ADAPTER.buyerEmpNo = "P20101";
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        var workflow =
                                new PrRegisteredWorkflow(
                                        access, jdbc, tasks, transactions, json, sqs, url, "VDF");
                        Runnable fill =
                                () -> assertThat(read(PR + "/submission").status()).isEqualTo(200);
                        workflow.publish();
                        switch (order) {
                            case "FILL_FIRST" -> {
                                fill.run();
                                workflow.consume();
                            }
                            case "EVENT_FIRST" -> {
                                workflow.consume();
                                assertThat(count("conversation WHERE channel = 'BUYER'")).isZero();
                                assertThat(count("notification")).isZero();
                                fill.run();
                            }
                            default -> together(workflow::consume, fill);
                        }
                        assertThat(
                                        count(
                                                "conversation WHERE session_key = '0010001046-00001' AND emp_no = 'P20101'"))
                                .isEqualTo(1);
                        assertThat(count("conversation WHERE channel = 'BUYER'")).isEqualTo(1);
                        assertThat(count("notification WHERE recipient_emp_no = 'P20101'"))
                                .isEqualTo(1);
                        assertThat(count("task_run WHERE task = 'PUBLISH'")).isEqualTo(1);
                        assertThat(count("task_run WHERE task = 'VENDOR_RECOMMEND'")).isEqualTo(1);
                    });
        }
    }

    @Test
    void recoveredRegistrationNotifiesTheBuyerOnce() {
        ADAPTER.buyerEmpNo = "P20101";
        ADAPTER.losePrResponse = true;
        submitDraft();
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("RESULT_WAIT");
        assertThat(count("notification")).isZero();
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        var workflow =
                                new PrRegisteredWorkflow(
                                        access, jdbc, tasks, transactions, json, sqs, url, "VDF");
                        for (int i = 0; i < 2; i++) {
                            assertThat(read(PR + "/submission").data().path("status").asString())
                                    .isEqualTo("REGISTERED");
                            workflow.publish();
                            workflow.consume();
                            assertThat(count("notification")).isEqualTo(1);
                        }
                    });
        }
    }

    @Test
    void preparesOnlyOpenLinesOfAnExistingRequest() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text,
                            erp_item_code, line_status, erp_line_ref, closed_at)
                        SELECT tenant_id, purchase_request_id, n, raw_text, erp_item_code, 'REGISTERED', '0000' || n,
                            CASE WHEN n = 3 THEN now() END
                        FROM venfit.purchase_request_line, generate_series(2, 3) n WHERE purchase_request_line_id = ?::uuid
                        """)
                .param(LINE)
                .update();
        UUID request = UUID.fromString("10000000-0000-4000-8000-000000000001");
        jdbc.sql("UPDATE venfit.purchase_request SET deleted_at = now()").update();
        PrRegisteredWorkflow.openBuyerConversations(jdbc, access.tenantId(), request);
        assertThat(count("conversation WHERE channel = 'BUYER'")).isZero();
        assertThat(count("notification")).isZero();

        jdbc.sql("UPDATE venfit.purchase_request SET deleted_at = NULL").update();
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now() WHERE closed_at IS NULL")
                .update();
        PrRegisteredWorkflow.openBuyerConversations(jdbc, access.tenantId(), request);
        assertThat(count("notification")).isZero();

        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = NULL WHERE line_no < 3")
                .update();
        for (int i = 0; i < 2; i++) {
            PrRegisteredWorkflow.openBuyerConversations(jdbc, access.tenantId(), request);
            assertThat(
                            jdbc.sql(
                                            "SELECT session_key FROM venfit.conversation WHERE channel = 'BUYER' ORDER BY 1")
                                    .query(String.class)
                                    .list())
                    .containsExactly("0010001046-00001", "0010001046-00002");
        }
        assertThat(
                        value(
                                """
                                SELECT concat_ws('|', recipient_emp_no, kind, purchase_request_id, status, message,
                                    jsonb_array_length(target_ref -> 'purchaseRequestLineIds')) FROM venfit.notification\
                                """))
                .isEqualTo("P20101|NEW_PR|" + request + "|PENDING|새 구매요청이 등록됐습니다.|2");
    }

    /** 구매요청 행을 잡아 두고 둘 다 그 잠금을 기다리는 것을 확인한 뒤 놓는다. */
    private void together(Runnable first, Runnable second) {
        List<CompletableFuture<Void>> calls =
                new TransactionTemplate(transactions)
                        .execute(status -> {
                            jdbc.sql("SELECT 1 FROM venfit.purchase_request FOR UPDATE")
                                    .query(Integer.class)
                                    .list();
                            var started =
                                    List.of(
                                            CompletableFuture.runAsync(first),
                                            CompletableFuture.runAsync(second));
                            await().pollInSameThread()
                                    .atMost(Duration.ofSeconds(20))
                                    .until(() -> {
                                        // 트랜잭션 안에서는 접속 목록이 처음 읽은 때로 고정돼 새 연결이 보이지 않는다
                                        jdbc.sql("SELECT pg_stat_clear_snapshot()::text")
                                                .query(String.class)
                                                .list();
                                        return count(
                                                        "purchase_request, pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'")
                                                == 2;
                                    });
                            return started;
                        });
        calls.forEach(CompletableFuture::join);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "P20101")
    void registersOneRunPerLineAsSystemWithOrWithoutABuyer(String buyer) {
        jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        jdbc.sql("DELETE FROM venfit.eval_run").update();
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = ?").param(buyer).update();
        UUID other =
                jdbc.sql(
                                """
                                INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text,
                                    erp_item_code, line_status, erp_line_ref)
                                SELECT tenant_id, purchase_request_id, 2, raw_text, erp_item_code, 'REGISTERED', '00002'
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid
                                RETURNING purchase_request_line_id
                                """)
                        .param(LINE)
                        .query(UUID.class)
                        .single();
        var payload =
                Map.of(
                        "purchaseRequestId",
                        "10000000-0000-4000-8000-000000000001",
                        "erpPrNo",
                        "0010001046",
                        "erpSystem",
                        "VDF",
                        "purchaseRequestLineIds",
                        List.of(LINE, other));
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        var workflow =
                                new PrRegisteredWorkflow(
                                        access, jdbc, tasks, transactions, json, sqs, url, "VDF");
                        for (int i = 0; i < 2; i++) {
                            String body =
                                    json.writeValueAsString(
                                            Map.of(
                                                    "eventId",
                                                    UUID.randomUUID(),
                                                    "type",
                                                    "pr.registered",
                                                    "payload",
                                                    payload));
                            sqs.sendMessage(
                                    SendMessageRequest.builder()
                                            .queueUrl(url)
                                            .messageBody(body)
                                            .build());
                            workflow.consume();
                        }
                        assertThat(count("eval_run")).isEqualTo(2);
                        assertThat(count("notification")).isEqualTo(buyer == null ? 0 : 1);
                        assertThat(count("conversation WHERE channel = 'BUYER'"))
                                .isEqualTo(buyer == null ? 0 : 2);
                        assertThat(
                                        count(
                                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND actor = 'SYSTEM' AND status = 'PENDING'"))
                                .isEqualTo(2);
                    });
        }
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            nullValues = "-",
            value = {
                "{\"specList\":[{\"specName\":\"호칭\",\"unit\":\"mm\",\"value\":8},{\"specName\":\"재질\",\"categorical\":\"황동\"}]} | 호칭 8 mm,재질 황동",
                "{\"specList\":[{\"specName\":\"재질\",\"value\":\"황동\"},{\"specName\":\"재질\",\"value\":\"철\"}]} | 재질 황동,재질 철",
                "{\"specList\":[{\"specName\":\"구경\",\"unit\":null,\"value\":8},{\"specName\":\"압력\",\"unit\":\"bar\",\"value\":null},{\"specName\":\"색\"}]} | 구경 8,압력 bar,색",
                "[{\"name\":\"규격\",\"value\":\"φ6\"}] | 규격 φ6",
                "{\"category\":[\"체결\"],\"specList\":[]} | -",
                "{\"specList\":null} | -",
                "[] | -",
                "\"φ6\" | -",
                "- | -"
            })
    void firstEvaluationHasOneRequiredCriterionPerSpecAndThreeReferences(
            String specs, String expected) {
        jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        jdbc.sql("DELETE FROM venfit.eval_run").update();
        specs(specs);
        receive();
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT concat_ws(' ', COALESCE(c #>> '{value,specName}', c #>> '{value,name}'), c #>> '{value,value}', c #>> '{value,categorical}', c #>> '{value,unit}')
                                        FROM venfit.eval_run, jsonb_array_elements(criteria) WITH ORDINALITY AS x (c, n)
                                        WHERE c ->> 'source' = 'PR_EXTRA' AND c ->> 'importance' = 'REQUIRED' AND c ->> 'meta_code' = 'product_spec' ORDER BY n
                                        """)
                                .query(String.class)
                                .list())
                .isEqualTo(expected == null ? List.of() : List.of(expected.split(",")));
        assertThat(
                        value(
                                """
                                SELECT string_agg(c ->> 'key', ',' ORDER BY n) FROM venfit.eval_run, jsonb_array_elements(criteria) WITH ORDINALITY AS x (c, n)
                                WHERE c ->> 'source' = 'BASE' AND c ->> 'importance' = 'REFERENCE' AND NOT c ?? 'meta_code'
                                """))
                .isEqualTo("CAPABILITY,STABILITY,TRADE_FIT");
        int all = 3 + (expected == null ? 0 : expected.split(",").length);
        assertThat(
                        value(
                                "SELECT count(*) || '/' || count(DISTINCT c ->> 'key') FROM venfit.eval_run, jsonb_array_elements(criteria) c"))
                .isEqualTo(all + "/" + all);

        // 다시 받아도 그 사이 바뀐 규격으로 조건을 고치지 않는다
        String before = value("SELECT criteria::text FROM venfit.eval_run");
        specs("{\"specList\":[{\"specName\":\"새 규격\",\"value\":1}]}");
        receive();
        assertThat(value("SELECT criteria::text FROM venfit.eval_run")).isEqualTo(before);
    }

    @Test
    void existingEvaluationKeepsItsEmptyCriteria() {
        jdbc.sql("UPDATE venfit.eval_run SET criteria = '[]'").update();
        receive();
        assertThat(value("SELECT criteria::text FROM venfit.eval_run")).isEqualTo("[]");
    }

    /** 채운 조건의 키로 T-13이 저장되고 U-040에서 읽힌다. */
    @Test
    void filledCriteriaAreJudgedAndShown() {
        jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        jdbc.sql("DELETE FROM venfit.eval_run").update();
        specs("{\"specList\":[{\"specName\":\"호칭\",\"unit\":\"mm\",\"value\":8}]}");
        receive();
        try {
            jdbc.sql(
                            """
                            INSERT INTO common_mirror.listing (listing_id, source_id, source_listing_key) VALUES (900000001, 900000001, 'E-01');
                            INSERT INTO common_mirror.listing_item (listing_item_id, listing_id) VALUES (7208, 900000001);
                            INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7208);
                            INSERT INTO common_mirror.business_status SELECT 7208, 900000001, registration_no, '계속사업자', now()
                                FROM common_mirror.business_registration WHERE vendor_id = 1014;
                            INSERT INTO common_mirror.source_vendor VALUES (1014, 900000001, 1014, '유니진공');
                            INSERT INTO common_mirror.supply_relation (supply_relation_id, evidence_id, source_id, listing_id, listing_item_id, source_vendor_id, role_code, vendor_id)
                                VALUES (7208, 7208, 900000001, 900000001, 7208, 1014, 'SELLER', 1014);
                            INSERT INTO common_mirror.graph_schema_version VALUES (900000001, 'E-01');
                            INSERT INTO common_mirror.product_spec VALUES (900000001, 7208, 900000001, '호칭', '8', '범주', '{}', 7208);
                            INSERT INTO venfit.app_config (config_key, tenant_id, value, updated_by)
                                SELECT 'mirror/applied/aurora', tenant_id, '{"bundle_version": 101}', 'A00001' FROM venfit.purchase_request;
                            UPDATE venfit.task_run SET status = 'RUNNING', started_at = now() WHERE task = 'VENDOR_RECOMMEND';
                            """)
                    .update();
            var judgments =
                    List.of(
                            judgment(
                                    "SPEC_1",
                                    true,
                                    Map.of(
                                            "verdict",
                                            "MET",
                                            "evidenceIds",
                                            List.of("7208"),
                                            "appliesTo",
                                            Map.of("productModelRef", "listing_item:7208"))),
                            unknown("CAPABILITY"),
                            unknown("STABILITY"),
                            unknown("TRADE_FIT"));
            assertThat(save(List.of(unknown("typo"))).status()).isEqualTo(422);
            var saved = save(judgments);
            assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);

            var shown =
                    read("/api/v1/purchase-request-lines/" + LINE + "/recommendation")
                            .data()
                            .path("runs")
                            .path(0);
            var shownCriteria = shown.path("criteria").valueStream().toList();
            assertThat(shownCriteria)
                    .filteredOn(c -> "SPEC_1".equals(c.path("criterionKey").asString()))
                    .singleElement()
                    .satisfies(c ->
                            assertThat(c.path("metaCode").asString()).isEqualTo("product_spec"));
            assertThat(shownCriteria)
                    .filteredOn(c -> "BASE".equals(c.path("criterionSource").asString()))
                    .hasSize(3)
                    .allSatisfy(c -> assertThat(c.has("metaCode")).isFalse());
            var criteria = new HashMap<String, String>();
            shown.path("criteria")
                    .forEach(c ->
                            criteria.put(
                                    c.path("criterionKey").asString(),
                                    c.path("criterionSource").asString()
                                            + "/"
                                            + c.path("isRequired").asBoolean()
                                            + "/"
                                            + c.path("value").path("value").asString("-")));
            assertThat(criteria)
                    .isEqualTo(
                            Map.of(
                                    "SPEC_1", "PR_EXTRA/true/8",
                                    "CAPABILITY", "BASE/false/-",
                                    "STABILITY", "BASE/false/-",
                                    "TRADE_FIT", "BASE/false/-"));
            assertThat(
                            shown.path("vendors")
                                    .path(0)
                                    .path("judgments")
                                    .valueStream()
                                    .map(j ->
                                            j.path("criterionKey").asString()
                                                    + "/"
                                                    + j.path("criterionSource").asString()
                                                    + "/"
                                                    + j.path("isRequired").asBoolean()
                                                    + "/"
                                                    + j.path("verdict").asString()))
                    .containsExactlyInAnyOrder(
                            "SPEC_1/PR_EXTRA/true/MET",
                            "CAPABILITY/BASE/false/UNKNOWN",
                            "STABILITY/BASE/false/UNKNOWN",
                            "TRADE_FIT/BASE/false/UNKNOWN");
        } finally {
            jdbc.sql(
                            """
                            DELETE FROM common_mirror.product_spec WHERE product_spec_id = 900000001;
                            DELETE FROM common_mirror.graph_schema_version WHERE graph_schema_version_id = 900000001;
                            DELETE FROM common_mirror.supply_relation WHERE source_id = 900000001;
                            DELETE FROM common_mirror.source_vendor WHERE source_id = 900000001;
                            DELETE FROM common_mirror.business_status WHERE evidence_id = 900000001;
                            DELETE FROM common_mirror.evidence WHERE evidence_id = 7208;
                            DELETE FROM common_mirror.listing_item WHERE listing_id = 900000001;
                            DELETE FROM common_mirror.listing WHERE listing_id = 900000001;
                            """)
                    .update();
        }
    }

    private static Map<String, Object> judgment(
            String key, boolean required, Map<String, Object> verdict) {
        var judgment = new HashMap<String, Object>(verdict);
        judgment.putAll(
                Map.of(
                        "criterionKey",
                        key,
                        "round",
                        "FIRST",
                        "isRequired",
                        required,
                        "judgedBy",
                        "LLM",
                        "reason",
                        "판정 사유"));
        return judgment;
    }

    private static Map<String, Object> unknown(String key) {
        return judgment(
                key,
                false,
                Map.of(
                        "verdict",
                        "UNKNOWN",
                        "unknownReason",
                        "NO_RESULT",
                        "evidenceIds",
                        List.of()));
    }

    /** T-13 */
    private Reply save(List<Map<String, Object>> judgments) {
        var body =
                Map.of(
                        "status",
                        "RECOMMENDABLE",
                        "erpTradingStatus",
                        "TRADABLE",
                        "bizStatus",
                        "계속사업자",
                        "rank",
                        1,
                        "reason",
                        "추천 사유",
                        "reasonEvidenceIds",
                        List.of("7208"),
                        "specMatch",
                        "VERIFIED",
                        "itemMatch",
                        Map.of("matchedSpecCount", 1, "totalSpecCount", 1, "matches", List.of()),
                        "judgments",
                        judgments);
        String taskRun =
                value("SELECT task_run_id FROM venfit.task_run WHERE task = 'VENDOR_RECOMMEND'");
        return call(
                put("/tools/v1/eval-runs/"
                                + value("SELECT eval_run_id FROM venfit.eval_run")
                                + "/vendors/1014")
                        .header("X-Pr-Line-Id", LINE)
                        .requestAttr(
                                ToolRun.NAME,
                                new ToolRun(UUID.fromString(taskRun), "VENDOR_RECOMMEND", "SYSTEM"))
                        .contentType("application/json")
                        .content(json.writeValueAsString(body)));
    }

    private void specs(String specs) {
        jdbc.sql("UPDATE venfit.purchase_request_line SET specs = ?::jsonb").param(specs).update();
    }

    /** 등록 이벤트를 한 번 받는다. */
    private void receive() {
        String body =
                json.writeValueAsString(
                        Map.of(
                                "eventId",
                                UUID.randomUUID(),
                                "type",
                                "pr.registered",
                                "payload",
                                Map.of(
                                        "purchaseRequestId",
                                        "10000000-0000-4000-8000-000000000001",
                                        "erpPrNo",
                                        "0010001046",
                                        "erpSystem",
                                        "VDF",
                                        "purchaseRequestLineIds",
                                        List.of(LINE))));
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        sqs.sendMessage(
                                SendMessageRequest.builder()
                                        .queueUrl(url)
                                        .messageBody(body)
                                        .build());
                        new PrRegisteredWorkflow(
                                        access, jdbc, tasks, transactions, json, sqs, url, "VDF")
                                .consume();
                    });
        }
        // 처리에 실패해도 consume은 예외를 내지 않는다
        assertThat(count("conversation WHERE channel = 'BUYER'")).isEqualTo(1);
    }

    @Test
    @EnabledIfEnvironmentVariable(
            named = "AWS_ENDPOINT_URL_SQS",
            matches = "http://127\\.0\\.0\\.1:[0-9]+")
    void schedulerPublishesAndRegistersRecommendationAfterRegistration() {
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        try (var context = new AnnotationConfigApplicationContext()) {
                            context.getEnvironment()
                                    .getPropertySources()
                                    .addFirst(
                                            new MapPropertySource(
                                                    "demo",
                                                    Map.of(
                                                            "PR_EVENTS_QUEUE_URL",
                                                            url,
                                                            "venfit.auth.erp",
                                                            "VDF")));
                            context.registerBean(Access.class, () -> access);
                            context.registerBean(JdbcClient.class, () -> jdbc);
                            context.registerBean(Tasks.class, () -> tasks);
                            context.registerBean(
                                    PlatformTransactionManager.class, () -> transactions);
                            context.registerBean(JsonMapper.class, () -> json);
                            context.register(PrEventsConfiguration.class);
                            context.refresh();
                            submitDraft();
                            await().atMost(Duration.ofSeconds(20))
                                    .untilAsserted(() -> {
                                        assertThat(
                                                        count(
                                                                "task_run WHERE task = 'PUBLISH' AND status = 'DONE'"))
                                                .isEqualTo(1);
                                        assertThat(
                                                        count(
                                                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND status = 'PENDING'"))
                                                .isEqualTo(1);
                                    });
                        }
                    });
        }
    }

    private void submitDraft() {
        jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        jdbc.sql("DELETE FROM venfit.eval_run").update();
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request SET status = 'CONFIRM_WAIT', request_key = NULL, erp_pr_no = NULL,
                            registered_at = NULL, buyer_emp_no = NULL
                        """)
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request_line SET line_status = 'READY', erp_line_ref = NULL, recommended_at = NULL
                        """)
                .update();
        login("M20101", Role.REQUESTER);
        assertThat(write(PR + "/submit", key(), Map.of("confirmedVersionNo", 1)).status())
                .isEqualTo(202);
    }

    private static SqsClient queue() {
        String endpoint = System.getenv("VENFIT_TEST_SQS_ENDPOINT");
        if (endpoint != null) {
            URI local = URI.create(endpoint);
            if (!"127.0.0.1".equals(local.getHost())) {
                throw new IllegalArgumentException("시연 SQS 주소는 127.0.0.1이어야 합니다.");
            }
            return SqsClient.builder()
                    .endpointOverride(local)
                    .region(Region.AP_NORTHEAST_2)
                    .build();
        }
        // CI에서 외부 큐 없이도 발행한 본문을 같은 소비·DB 경로에 전달한다.
        SqsClient sqs = mock(SqsClient.class);
        var messages = new ArrayDeque<Message>();
        when(sqs.sendMessage(any(SendMessageRequest.class)))
                .thenAnswer(invocation -> {
                    SendMessageRequest request = invocation.getArgument(0);
                    String id = UUID.randomUUID().toString();
                    messages.add(
                            Message.builder()
                                    .messageId(id)
                                    .receiptHandle(id)
                                    .body(request.messageBody())
                                    .build());
                    return SendMessageResponse.builder().messageId(id).build();
                });
        when(sqs.receiveMessage(any(ReceiveMessageRequest.class)))
                .thenAnswer(invocation ->
                        ReceiveMessageResponse.builder()
                                .messages(
                                        messages.isEmpty() ? List.of() : List.of(messages.remove()))
                                .build());
        return sqs;
    }

    private static void withQueue(SqsClient sqs, Consumer<String> test) {
        if (System.getenv("VENFIT_TEST_SQS_ENDPOINT") == null) {
            test.accept("http://127.0.0.1/pr-events");
            return;
        }
        String name = "pr-events-test-" + key();
        String url = sqs.createQueue(request -> request.queueName(name)).queueUrl();
        try {
            test.accept(url);
        } finally {
            sqs.deleteQueue(request -> request.queueUrl(url));
        }
    }
}
