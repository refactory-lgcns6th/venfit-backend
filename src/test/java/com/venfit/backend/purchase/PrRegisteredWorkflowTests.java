package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.rfq.RfqApiTest;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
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
                                    .until(() ->
                                            count(
                                                            "purchase_request, pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'")
                                                    == 2);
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
