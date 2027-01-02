package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.rfq.FakeAdapter.Mail;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/** 표를 잠가 두 트랜잭션을 읽기와 커밋 사이에 세우고 겹치게 한다. */
class RfqRaceTests extends RfqApiTest {

    static final String OTHER_LINE = "10000000-0000-4000-8000-000000000012";

    @Autowired TransactionTemplate tx;
    @Autowired ReplyCollector collector;

    @BeforeEach
    void otherLine() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (purchase_request_line_id, tenant_id, purchase_request_id, line_no, raw_text, item_name, erp_item_code,
                                requested_qty, requested_uom, line_status, erp_line_ref)
                        SELECT ?::uuid, tenant_id, purchase_request_id, 2, raw_text, item_name, erp_item_code, requested_qty, requested_uom, line_status, '00002'
                        FROM venfit.purchase_request_line\
                        """)
                .param(OTHER_LINE)
                .update();
        select(1014);
        targets.select(UUID.fromString(OTHER_LINE), 1014, null, "P20101");
    }

    @Test
    void sameKeyOnTwoLinesMakesOneRequest() {
        String key = key();
        var body = new HashMap<>(rfqBody(1014L));
        body.put("replyDeadline", "2031-01-01T00:00:00Z");
        var replies =
                together(
                        "task_run",
                        () -> write(path(LINE), key, body),
                        () -> write(path(OTHER_LINE), key, body));
        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(202, 409);
        assertThat(count("work_record WHERE kind = 'RFQ_TARGET_CONFIRMED'")).isEqualTo(1);
        assertThat(count("rfq_vendor WHERE reply_deadline = '2031-01-01T00:00:00Z'")).isEqualTo(1);
    }

    @Test
    void sameKeyOnTwoDraftsSendsOne() {
        var drafts =
                List.of(LINE, OTHER_LINE).stream()
                        .map(line -> {
                            toolLine = line;
                            return draft(
                                    write(path(line), key(), rfqBody(1014L))
                                            .data()
                                            .path("rfqVendorIds")
                                            .get(0)
                                            .asString(),
                                    "견적 요청");
                        })
                        .toList();
        String key = key();
        var replies =
                together(
                        "approval",
                        () -> approve(drafts.get(0), key),
                        () -> approve(drafts.get(1), key));
        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(202, 409);
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(count("approval")).isEqualTo(1);
    }

    @Test
    void replyStoredWhileTheSendIsConfirmedIsLinked() {
        ADAPTER.send = "UNKNOWN";
        Draft draft =
                draft(
                        write(path(LINE), key(), rfqBody(1014L))
                                .data()
                                .path("rfqVendorIds")
                                .get(0)
                                .asString(),
                        "견적 요청");
        String execution = approve(draft, key()).data().path("executionId").asString();
        ADAPTER.inbox.add(
                new Mail(
                        "7",
                        "sales@v14.example",
                        "1",
                        "Subject: RE\n\n견적".getBytes(StandardCharsets.UTF_8)));
        var running =
                tx.execute(status -> {
                    // 회신 저장은 보낸 메일을 찾아본 뒤 후보 업체의 이름을 읽다가 멈춘다.
                    jdbc.sql("LOCK TABLE common_mirror.vendor IN ACCESS EXCLUSIVE MODE").update();
                    var collect = CompletableFuture.runAsync(collector::collect);
                    await(() -> waiting() == 1);
                    var reconcile = CompletableFuture.runAsync(() -> reconcile(execution));
                    await(() -> reconcile.isDone() || waiting() == 2);
                    return List.of(collect, reconcile);
                });
        running.forEach(CompletableFuture::join);
        assertThat(value("SELECT process_status FROM venfit.mail_message WHERE direction = 'IN'"))
                .isEqualTo("LINKED");
        assertThat(
                        value(
                                "SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = '"
                                        + draft.rfqVendorId()
                                        + "'"))
                .isEqualTo("REPLIED_NO_QUOTE");
    }

    /** 회신 하나가 두 품목행에 연결되면 어느 품목행으로도 분류할 수 있고, 품목행을 기다리는 동안 메일을 잡고 있지 않는다. */
    @Test
    void classifyLocksEveryLinkedLineBeforeTheMail() {
        var sent =
                List.of(LINE, OTHER_LINE).stream()
                        .map(line -> {
                            toolLine = line;
                            return draft(
                                    write(path(line), key(), rfqBody(1014L))
                                            .data()
                                            .path("rfqVendorIds")
                                            .get(0)
                                            .asString(),
                                    "견적 요청");
                        })
                        .toList();
        approve(sent.get(0), key());
        ADAPTER.inbox.add(
                new Mail(
                        "7",
                        "sales@v14.example",
                        "1",
                        "Subject: RE\nContent-Type: text/plain; charset=UTF-8\nContent-Transfer-Encoding: 8bit\n\n견적 합계 100원"
                                .getBytes(StandardCharsets.UTF_8)));
        collector.collect();
        String mail =
                value(
                        "SELECT mail_message_id FROM venfit.mail_message WHERE direction = 'IN' AND process_status = 'LINKED'");
        jdbc.sql(
                        """
                        INSERT INTO venfit.mail_message_link (tenant_id, mail_message_id, rfq_vendor_id, linked_by)
                        SELECT tenant_id, ?::uuid, rfq_vendor_id, 'P20101' FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?::uuid\
                        """)
                .params(mail, sent.get(1).rfqVendorId().toString())
                .update();
        assertThat(classify(mail, UUID.randomUUID().toString()).status()).isEqualTo(404);

        var running =
                tx.execute(status -> {
                    jdbc.sql(
                                    "SELECT 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid FOR UPDATE")
                            .param(OTHER_LINE)
                            .query(Integer.class)
                            .single();
                    var call = CompletableFuture.supplyAsync(() -> classify(mail, OTHER_LINE));
                    await(() -> waiting() == 1);
                    jdbc.sql(
                                    "SELECT 1 FROM venfit.mail_message WHERE mail_message_id = ?::uuid FOR UPDATE NOWAIT")
                            .param(mail)
                            .query(Integer.class)
                            .single();
                    return call;
                });
        assertThat(running.join().data().path("replyType").asString()).isEqualTo("QUOTE");
        assertThat(count("quote")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void releaseAndApprovalOfOneVendorDoNotBothSucceed(boolean releaseFirst) {
        Draft draft =
                draft(
                        write(path(LINE), key(), rfqBody(1014L))
                                .data()
                                .path("rfqVendorIds")
                                .get(0)
                                .asString(),
                        "견적 요청");
        Supplier<Reply> release =
                () ->
                        write(
                                "/api/v1/purchase-request-lines/" + LINE + "/rfq-target-choices",
                                null,
                                Map.of(
                                        "vendorId",
                                        1014,
                                        "action",
                                        "REMOVED",
                                        "evalCandidateId",
                                        "10000000-0000-4000-8000-000000000031"));
        Supplier<Reply> approval = () -> approve(draft, key());
        var running =
                tx.execute(status -> {
                    // 먼저 온 요청은 업체를 바꾸다가, 나중 요청은 품목행에서 기다린다.
                    jdbc.sql("LOCK TABLE venfit.rfq_vendor IN SHARE MODE").update();
                    var first = CompletableFuture.supplyAsync(releaseFirst ? release : approval);
                    await(() -> waiting() == 1);
                    var second = CompletableFuture.supplyAsync(releaseFirst ? approval : release);
                    await(() -> waiting() == 2);
                    return List.of(first, second);
                });
        var first = running.get(0).join();
        var second = running.get(1).join();
        assertThat(first.status()).isEqualTo(releaseFirst ? 200 : 202);
        assertThat(second.code())
                .isEqualTo(releaseFirst ? "VENDOR_NOT_ELIGIBLE" : "RFQ_ALREADY_SENT");
        assertThat(ADAPTER.sends()).hasSize(releaseFirst ? 0 : 1);
    }

    private Reply classify(String mail, String line) {
        return call(
                MockMvcRequestBuilders.post("/tools/v1/received-messages/" + mail + "/classify")
                        .header("X-Pr-Line-Id", line)
                        .contentType("application/json")
                        .content("{}"));
    }

    /** 표에 쓰지 못하게 막아 두 요청이 모두 확인을 마치고 기다리게 한 뒤 함께 풀어 준다. */
    private List<Reply> together(String table, Supplier<Reply> one, Supplier<Reply> two) {
        return tx
                .execute(status -> {
                    jdbc.sql("LOCK TABLE venfit." + table + " IN SHARE MODE").update();
                    var calls =
                            List.of(
                                    CompletableFuture.supplyAsync(one),
                                    CompletableFuture.supplyAsync(two));
                    await(() -> waiting() == 2);
                    return calls;
                })
                .stream()
                .map(CompletableFuture::join)
                .toList();
    }

    private int waiting() {
        // 트랜잭션 안에서는 접속 목록이 처음 읽은 때로 고정돼 새 연결이 보이지 않는다
        jdbc.sql("SELECT pg_stat_clear_snapshot()::text").query(String.class).list();
        return jdbc.sql(
                        "SELECT count(DISTINCT l.pid) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid WHERE NOT l.granted AND a.datname = current_database()")
                .query(Integer.class)
                .single();
    }

    private static void await(BooleanSupplier condition) {
        Instant end = Instant.now().plus(Duration.ofSeconds(10));
        while (!condition.getAsBoolean()) {
            assertThat(Instant.now()).as("10초 안에 겹치지 않았다").isBefore(end);
            Thread.onSpinWait();
        }
    }

    private static String path(String line) {
        return "/api/v1/purchase-request-lines/" + line + "/rfqs";
    }
}
