package com.venfit.backend.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class ChatHistoryTests {

    private static final String PATH = "/api/v1/chat/sessions";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;
    @Autowired ChatTurns turns;

    record Reply(int status, JsonNode body) {

        JsonNode data() {
            return body.path("data");
        }

        String code() {
            return body.path("error").path("code").asString();
        }
    }

    @BeforeEach
    void requester() {
        login("M77", Role.REQUESTER);
    }

    @AfterEach
    void restoreUser() {
        login("P20101", Role.BUYER);
    }

    @Test
    void listShowsHowEachConversationIsLinked() {
        UUID plain = conversation("M77", 1);
        UUID unidentified = conversation("M77", 2);
        line(request(unidentified, "DRAFTING", null), 1, null, "볼트", "NEEDS_ANSWER");
        UUID linked = conversation("M77", 3);
        UUID request = request(linked, "REGISTERED", "PR-77");
        line(request, 1, "MAT-1", "육각 볼트 M8", "REGISTERED");
        line(request, 2, "MAT-1", "육각 볼트 M8", "REGISTERED");
        // 본문에 번호를 적었을 뿐인 대화는 구매요청과 잇지 않는다.
        message(plain, "USER", "PR-77 어떻게 됐나요", null);

        var reply = get("");
        assertThat(reply.status()).isEqualTo(200);
        assertThat(ids(reply)).containsExactly(plain, unidentified, linked);
        assertThat(reply.data().path(0).propertyNames())
                .containsExactlyInAnyOrder(
                        "conversationId",
                        "lastActiveAt",
                        "isReadOnly",
                        "linkStatus",
                        "prNos",
                        "items",
                        "hasActiveWork");
        assertThat(texts(reply, "linkStatus"))
                .containsExactly("BEFORE_REGISTRATION", "ITEM_UNIDENTIFIED", "LINKED");
        assertThat(texts(reply, "hasActiveWork")).containsExactly("false", "true", "true");
        assertThat(reply.data().path(0).path("prNos").size()).isZero();
        assertThat(reply.data().path(1).path("items").path(0).path("itemCode").isNull()).isTrue();
        assertThat(reply.data().path(2).path("prNos")).isEqualTo(json.readTree("[\"PR-77\"]"));
        assertThat(reply.data().path(2).path("items"))
                .isEqualTo(json.readTree("[{\"itemCode\":\"MAT-1\",\"itemName\":\"육각 볼트 M8\"}]"));
    }

    /** 등록됐을 수도 있는 대화를 등록 전으로 보이지 않는다. */
    @Test
    void unknownLinkIsNotShownAsBeforeRegistration() {
        UUID waiting = conversation("M77", 1);
        UUID request = request(waiting, "RESULT_WAIT", null);
        line(request, 1, "MAT-1", "볼트", "NEEDS_ANSWER");
        for (String status : List.of("SUBMITTING", "RESULT_WAIT")) {
            jdbc.sql("UPDATE venfit.purchase_request SET status = ? WHERE purchase_request_id = ?")
                    .params(status, request)
                    .update();
            assertThat(texts(get(""), "linkStatus")).containsExactly("UNVERIFIED");
        }
        assertThat(get("/" + waiting).data().path("linkStatus").asString()).isEqualTo("UNVERIFIED");
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'CORRECTION_WAIT' WHERE purchase_request_id = ?")
                .param(request)
                .update();
        assertThat(texts(get(""), "linkStatus")).containsExactly("BEFORE_REGISTRATION");

        jdbc.sql("UPDATE venfit.conversation SET channel = 'BUYER' WHERE conversation_id = ?")
                .param(conversation("P78", 1))
                .update();
        login("P78", Role.BUYER);
        assertThat(texts(get(""), "linkStatus")).containsExactly("UNVERIFIED");
    }

    @Test
    void everyConditionMustMatchTheSameLine() {
        UUID bolt = conversation("M77", 1);
        line(request(bolt, "REGISTERED", "PR-1"), 1, "MAT-1", "육각 볼트 M8", "REGISTERED");
        line(request(bolt, "REGISTERED", "PR-2"), 1, "MAT-2", "Hex 너트", "REGISTERED");
        conversation("M77", 2);

        assertThat(ids(get("?itemName=볼트"))).containsExactly(bolt);
        assertThat(ids(get("?itemName=hex"))).containsExactly(bolt);
        assertThat(ids(get("?itemCode=MAT-1&prNo=PR-1&itemName=볼트"))).containsExactly(bolt);
        assertThat(ids(get("?itemCode=MAT-1&prNo=PR-2"))).isEmpty();
        assertThat(ids(get("?itemCode=MAT"))).isEmpty();
        assertThat(ids(get("?prNo=PR"))).isEmpty();
        assertThat(ids(get("?itemName=%25"))).isEmpty();
        assertThat(ids(get("?itemName="))).hasSize(2);
    }

    @Test
    void periodIsTheKoreanDateOfTheLastTurn() {
        UUID late = conversation("M77", 0);
        UUID early = conversation("M77", 0);
        active(late, "2026-12-10T14:59:59.999999Z");
        active(early, "2026-12-09T15:00:00Z");
        UUID next = conversation("M77", 0);
        active(next, "2026-12-10T15:00:00Z");

        assertThat(ids(get("?from=2026-12-10&to=2026-12-10"))).containsExactly(late, early);
        assertThat(ids(get("?from=2026-12-11"))).containsExactly(next);
        assertThat(get("?to=9999-12-31").status()).isEqualTo(200);
        for (String wrong :
                List.of(
                        "from=어제",
                        "itemName=%00",
                        "prNo=PR%00",
                        "to=%2B10000-01-01",
                        "from=%2B999999999-12-31",
                        "cursor=x",
                        "cursor=2026-12-10T00:00:00Z_x",
                        "cursor=%2B999999999-12-31T00:00:00Z_" + late,
                        "limit=0")) {
            var reply = get("?" + wrong);
            assertThat(reply.status()).as(wrong).isEqualTo(400);
            assertThat(reply.code()).as(wrong).isEqualTo("INVALID_QUERY");
        }
    }

    @Test
    void pagesHaveNoGapOrRepeat() {
        var all = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            all.add(conversation("M77", 1));
        }
        jdbc.sql(
                        "UPDATE venfit.conversation SET last_turn_at = '2026-12-20T00:00:00.123456Z' WHERE emp_no = 'M77'")
                .update();
        var paged = new ArrayList<UUID>();
        String cursor = null;
        do {
            var page = get("?limit=2" + (cursor == null ? "" : "&cursor=" + cursor));
            paged.addAll(ids(page));
            JsonNode next = page.body().path("meta").path("nextCursor");
            cursor = next.isNull() ? null : next.asString();
        } while (cursor != null);
        assertThat(paged).hasSize(5).containsExactlyInAnyOrderElementsOf(all);
    }

    @Test
    void onlyConversationsTheUserMaySeeNowAreShown() {
        UUID mine = conversation("M77", 1);
        UUID others = conversation("M78", 1);
        UUID request = request(others, "REGISTERED", "PR-78");
        UUID line = line(request, 1, "MAT-1", "볼트", "REGISTERED");
        line(request, 2, "MAT-2", "너트", "REGISTERED"); // 다른 품목행은 이 대화에 나오지 않는다
        UUID buyers = lineConversation("P77", line);
        UUID otherTenant = conversation("M77", 1);
        jdbc.sql(
                        "UPDATE venfit.conversation SET tenant_id = gen_random_uuid() WHERE conversation_id = ?")
                .param(otherTenant)
                .update();

        assertThat(ids(get(""))).containsExactly(mine);
        assertHidden(others);
        assertHidden(buyers);
        assertHidden(otherTenant);
        assertHidden(UUID.randomUUID());

        // 역할이 바뀌면 전에 쓰던 대화도 보이지 않는다.
        login("M77", Role.BUYER);
        assertThat(ids(get(""))).isEmpty();
        assertHidden(mine);

        login("P77", Role.BUYER);
        assertThat(ids(get("?prNo=PR-78"))).containsExactly(buyers);
        var detail = get("/" + buyers).data();
        assertThat(detail.path("linkStatus").asString()).isEqualTo("LINKED");
        assertThat(detail.path("currentStatus").size()).isEqualTo(1);
        assertThat(detail.path("currentStatus").path(0).path("purchaseRequestLineId").asString())
                .isEqualTo(line.toString());

        // 담당자가 바뀌면 이전 담당자는 대화의 존재도 알 수 없다.
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET buyer_emp_no = 'P78' WHERE purchase_request_id = ?")
                .param(request)
                .update();
        assertThat(ids(get(""))).isEmpty();
        assertHidden(buyers);

        login("P77", Role.OPERATOR);
        assertThat(get("").code()).isEqualTo("FORBIDDEN");
        assertThat(get("/" + buyers).code()).isEqualTo("FORBIDDEN");
    }

    @Test
    void detailKeepsTheRecordAndReadsTheCurrentStatus() {
        UUID conversation = conversation("M77", 1);
        UUID request = request(conversation, "REGISTERED", "PR-77");
        UUID first = line(request, 1, "MAT-1", "볼트", "REGISTERED");
        UUID second = line(request, 2, "MAT-2", "너트", "REGISTERED");
        message(conversation, "USER", "볼트 200개", null);
        message(conversation, "ASSISTANT", "등록했습니다.", "{\"a\": 1}");
        String before = saved();

        var detail = get("/" + conversation).data();
        assertThat(detail.propertyNames())
                .containsExactlyInAnyOrder(
                        "conversationId",
                        "isReadOnly",
                        "readOnlyReason",
                        "linkStatus",
                        "messages",
                        "currentStatus",
                        "resumable");
        assertThat(detail.path("isReadOnly").asBoolean()).isFalse();
        assertThat(detail.path("readOnlyReason").isNull()).isTrue();
        var messages = detail.path("messages");
        assertThat(messages.path(0).propertyNames())
                .containsExactlyInAnyOrder(
                        "chatMessageId", "turnId", "role", "content", "refs", "createdAt");
        assertThat(messages.path(0).path("content").asString()).isEqualTo("볼트 200개");
        assertThat(messages.path(0).path("refs").isNull()).isTrue();
        assertThat(messages.path(1).path("role").asString()).isEqualTo("ASSISTANT");
        assertThat(messages.path(1).path("refs").path("a").asInt()).isEqualTo(1);
        assertThat(detail.path("currentStatus").path(0).path("purchaseRequestLineId").asString())
                .isEqualTo(first.toString());
        assertThat(saved()).isEqualTo(before);

        // 한 행만 삭제되면 업무가 남아 있고, 모두 삭제되면 읽기 전용이다.
        close(second);
        detail = get("/" + conversation).data();
        assertThat(detail.path("isReadOnly").asBoolean()).isFalse();
        assertThat(detail.path("currentStatus").path(1).path("status").asString())
                .isEqualTo("LINE_DELETED");
        close(first);
        detail = get("/" + conversation).data();
        assertThat(detail.path("isReadOnly").asBoolean()).isTrue();
        assertThat(detail.path("readOnlyReason").asString()).isNotBlank();
        assertThat(detail.path("messages").size()).isEqualTo(2);
        assertThat(get("").data().path(0).path("hasActiveWork").asBoolean()).isFalse();
    }

    @Test
    void cancelledRequestLeavesAReadOnlyConversation() {
        UUID conversation = conversation("M77", 1);
        UUID request = request(conversation, "DRAFTING", null);
        line(request, 1, null, "볼트", "NEEDS_ANSWER");
        assertThat(get("").data().path(0).path("hasActiveWork").asBoolean()).isTrue();
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'CANCELLED' WHERE purchase_request_id = ?")
                .param(request)
                .update();
        var row = get("").data().path(0);
        assertThat(row.path("hasActiveWork").asBoolean()).isFalse();
        assertThat(row.path("isReadOnly").asBoolean()).isTrue();
        // 같은 대화에서 새로 시작한 업무가 있으면 이어 쓸 수 있다.
        request(conversation, "DRAFTING", null);
        assertThat(get("").data().path(0).path("isReadOnly").asBoolean()).isFalse();
    }

    @Test
    void finishedTransferIsNotActiveWork() {
        UUID conversation = conversation("M77", 1);
        UUID line =
                line(request(conversation, "REGISTERED", "PR-77"), 1, "MAT-1", "볼트", "REGISTERED");
        transfer(line, "DONE");
        var row = get("").data().path(0);
        assertThat(row.path("hasActiveWork").asBoolean()).isFalse();
        assertThat(row.path("isReadOnly").asBoolean()).isFalse();
        // 전송 뒤에 온 견적을 다시 반영하는 중이면 진행 중이다.
        transfer(line, "APPROVAL_WAIT");
        assertThat(get("").data().path(0).path("hasActiveWork").asBoolean()).isTrue();
    }

    @Test
    void expiredConversationIsListedWithoutItsText() {
        UUID expired = conversation("M77", 90 * 24);
        message(expired, "USER", "지난 질문", null);
        var row = get("").data().path(0);
        assertThat(row.path("isReadOnly").asBoolean()).isTrue();
        var reply = get("/" + expired);
        assertThat(reply.status()).isEqualTo(410);
        assertThat(reply.code()).isEqualTo("RETENTION_EXPIRED");
        assertThat(reply.body().toString()).doesNotContain("지난 질문");
    }

    /** 등록 전에는 구매요청 상태를, 등록 뒤에는 구매요청 상세(U-021)와 같은 단계를 준다. */
    @Test
    void resumeTellsWhereTheWorkStopped() {
        UUID conversation = conversation("M77", 24);
        UUID request = request(conversation, "DRAFTING", null);
        UUID line = line(request, 1, "MAT-1", "볼트", "NEEDS_ANSWER");
        UUID other = conversation("M77", 1);
        String before = saved();

        var resumed = resume(conversation);
        assertThat(resumed.status()).isEqualTo(200);
        assertThat(resumed.data().propertyNames())
                .containsExactlyInAnyOrder(
                        "conversationId", "taskRunId", "stage", "purchaseRequestId");
        assertThat(resumed.data().path("conversationId").asString())
                .isEqualTo(conversation.toString());
        assertThat(resumed.data().path("taskRunId").isNull()).isTrue();
        assertThat(resumed.data().path("stage").asString()).isEqualTo("DRAFTING");
        assertThat(resumed.data().path("purchaseRequestId").asString())
                .isEqualTo(request.toString());

        UUID latest = run(conversation, "CHAT", 1);
        run(conversation, "CHAT", 2);
        run(conversation, "VENDOR_RECOMMEND", 0);
        run(other, "CHAT", 0);
        assertThat(resume(conversation).data().path("taskRunId").asString())
                .isEqualTo(latest.toString());

        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'REGISTERED', erp_pr_no = 'PR-77' WHERE purchase_request_id = ?")
                .param(request)
                .update();
        // 추천이 끝나기 전이면 U-021처럼 단계가 없다.
        assertThat(resume(conversation).data().path("stage").isNull()).isTrue();
        record(line, "RECOMMEND_DONE");
        record(line, "MAIL_SENT");
        assertThat(resume(conversation).data().path("stage").asString()).isEqualTo("RFQ");

        // 확인만 하므로 새 실행도, 대화의 활동 시각도 생기지 않는다.
        assertThat(jdbc.sql("SELECT count(*) FROM venfit.task_run").query(Integer.class).single())
                .isEqualTo(4);
        assertThat(saved()).isEqualTo(before);
    }

    @Test
    void resumeDoesNotChooseBetweenActiveRequests() {
        UUID conversation = conversation("M77", 1);
        UUID first = request(conversation, "DRAFTING", null);
        line(first, 1, null, "와셔", "NEEDS_ANSWER");
        UUID second = request(conversation, "REGISTERED", "PR-77");
        UUID line = line(second, 1, "MAT-1", "볼트", "REGISTERED");
        line(second, 2, "MAT-2", "너트", "REGISTERED"); // 품목행이 여럿이어도 구매요청은 하나다
        var both = resume(conversation);
        assertThat(both.status()).isEqualTo(200);
        assertThat(both.data().path("stage").isNull()).isTrue();
        assertThat(both.data().has("purchaseRequestId")).isFalse();

        // 끝난 구매요청은 세지 않는다.
        transfer(line, "DONE");
        assertThat(resume(conversation).data().has("purchaseRequestId")).isFalse();
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'CANCELLED' WHERE purchase_request_id = ?")
                .param(first)
                .update();
        assertThat(resume(conversation).data().path("purchaseRequestId").asString())
                .isEqualTo(second.toString());
    }

    @Test
    void conversationWithoutActiveWorkIsNotResumable() {
        assertNotResumable(conversation("M77", 1));

        UUID cancelled = conversation("M77", 1);
        request(cancelled, "CANCELLED", null);
        assertNotResumable(cancelled);

        UUID deleted = conversation("M77", 1);
        close(line(request(deleted, "REGISTERED", "PR-1"), 1, "MAT-1", "볼트", "REGISTERED"));
        assertNotResumable(deleted);

        UUID transferred = conversation("M77", 1);
        transfer(
                line(request(transferred, "REGISTERED", "PR-2"), 1, "MAT-1", "볼트", "REGISTERED"),
                "DONE");
        assertNotResumable(transferred);

        // 메시지를 더 보낼 수 없는 대화는 업무가 남아 있어도 이어 쓸 수 없다.
        UUID closed = conversation("M77", 1);
        line(request(closed, "DRAFTING", null), 1, null, "볼트", "NEEDS_ANSWER");
        jdbc.sql("UPDATE venfit.conversation SET status = 'CLOSED' WHERE conversation_id = ?")
                .param(closed)
                .update();
        assertNotResumable(closed);

        UUID expired = conversation("M77", 90 * 24);
        line(request(expired, "DRAFTING", null), 1, null, "볼트", "NEEDS_ANSWER");
        var reply = resume(expired);
        assertThat(reply.status()).isEqualTo(410);
        assertThat(reply.code()).isEqualTo("RETENTION_EXPIRED");
    }

    /** 메시지를 보낼 때마다 생길 수 있는 빈 초안은 이어 쓸 업무가 아니고, 다른 업무의 답도 바꾸지 않는다. */
    @Test
    void chattingAloneIsNotWorkToResume() {
        UUID greeting = conversation("M77", 1);
        turns.begin(greeting, "key-1", "안녕하세요", null);
        assertNotResumable(greeting);

        UUID cancelled = conversation("M77", 1);
        request(cancelled, "CANCELLED", null);
        turns.begin(cancelled, "key-1", "취소됐나요", null);
        assertNotResumable(cancelled);

        UUID registered = conversation("M77", 1);
        UUID request = request(registered, "REGISTERED", "PR-77");
        record(line(request, 1, "MAT-1", "볼트", "REGISTERED"), "RECOMMEND_DONE");
        turns.begin(registered, "key-1", "어떻게 됐나요", null);
        var resumed = resume(registered).data();
        assertThat(resumed.path("stage").asString()).isEqualTo("RECOMMEND");
        assertThat(resumed.path("purchaseRequestId").asString()).isEqualTo(request.toString());
    }

    @Test
    void onlyTheCurrentBuyerResumesALineConversation() {
        UUID request = request(conversation("M78", 1), "REGISTERED", "PR-78");
        UUID line = line(request, 1, "MAT-1", "볼트", "REGISTERED");
        record(line, "MAIL_SENT");
        record(line(request, 2, "MAT-2", "너트", "REGISTERED"), "RECOMMEND_DONE");
        UUID buyers = lineConversation("P77", line);
        assertThat(resume(buyers).status()).isEqualTo(404);

        login("P77", Role.BUYER);
        var resumed = resume(buyers);
        assertThat(resumed.status()).isEqualTo(200);
        // 다른 품목행이 더 늦어도 이 대화의 품목행 단계를 준다.
        assertThat(resumed.data().path("stage").asString()).isEqualTo("RFQ");
        assertThat(resumed.data().path("purchaseRequestId").asString())
                .isEqualTo(request.toString());

        jdbc.sql(
                        "UPDATE venfit.purchase_request SET buyer_emp_no = 'P78' WHERE purchase_request_id = ?")
                .param(request)
                .update();
        assertThat(resume(buyers).code()).isEqualTo("NOT_FOUND");

        login("P77", Role.OPERATOR);
        assertThat(resume(buyers).code()).isEqualTo("FORBIDDEN");
    }

    /** U-005. 상세(U-004)의 resumable과 언제나 같은 답인지도 본다. */
    private Reply resume(UUID conversation) {
        var reply = call(MockMvcRequestBuilders.post(PATH + "/" + conversation + "/resume"));
        var detail = get("/" + conversation);
        assertThat(detail.data().path("resumable").asBoolean(false))
                .isEqualTo(reply.status() == 200);
        return reply;
    }

    private void assertNotResumable(UUID conversation) {
        var reply = resume(conversation);
        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("NOT_RESUMABLE");
    }

    private void assertHidden(UUID conversation) {
        var reply = get("/" + conversation);
        assertThat(reply.status()).isEqualTo(404);
        assertThat(reply.code()).isEqualTo("NOT_FOUND");
    }

    private UUID conversation(String empNo, int hoursAgo) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status, last_turn_at)
                        SELECT tenant_id, ?, 'REQUESTER', 'OPEN', now() - make_interval(hours => ?) FROM venfit.purchase_request LIMIT 1
                        RETURNING conversation_id\
                        """)
                .params(empNo, hoursAgo)
                .query(UUID.class)
                .single();
    }

    private UUID lineConversation(String empNo, UUID line) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.conversation (tenant_id, emp_no, channel, purchase_request_line_id, session_key, status)
                        SELECT tenant_id, ?, 'BUYER', purchase_request_line_id, 'key-77', 'OPEN' FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?
                        RETURNING conversation_id\
                        """)
                .params(empNo, line)
                .query(UUID.class)
                .single();
    }

    private UUID request(UUID conversation, String status, String prNo) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, erp_pr_no)
                        SELECT tenant_id, conversation_id, emp_no, 'P77', ?, ? FROM venfit.conversation WHERE conversation_id = ?
                        RETURNING purchase_request_id\
                        """)
                .params(status, prNo, conversation)
                .query(UUID.class)
                .single();
    }

    private UUID line(UUID request, int no, String itemCode, String itemName, String status) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, erp_item_code, item_name, line_status)
                        SELECT tenant_id, purchase_request_id, ?, '원문', ?, ?, ? FROM venfit.purchase_request WHERE purchase_request_id = ?
                        RETURNING purchase_request_line_id\
                        """)
                .params(no, itemCode, itemName, status, request)
                .query(UUID.class)
                .single();
    }

    private void transfer(UUID line, String status) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.draft (tenant_id, purchase_request_line_id, kind, status, current_version_no)
                        SELECT tenant_id, purchase_request_line_id, 'ERP_TRANSFER', ?, 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?\
                        """)
                .params(status, line)
                .update();
    }

    private void message(UUID conversation, String role, String content, String refs) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.chat_message (tenant_id, conversation_id, turn_id, role, content, refs)
                        SELECT tenant_id, conversation_id, gen_random_uuid(), ?, ?, ?::jsonb FROM venfit.conversation WHERE conversation_id = ?\
                        """)
                .params(role, content, refs, conversation)
                .update();
    }

    private UUID run(UUID conversation, String task, int hoursAgo) {
        return jdbc.sql(
                        """
                        WITH m AS (
                            INSERT INTO venfit.chat_message (tenant_id, conversation_id, turn_id, role, content)
                            SELECT tenant_id, conversation_id, gen_random_uuid(), 'USER', '질문' FROM venfit.conversation WHERE conversation_id = ?
                            RETURNING tenant_id, chat_message_id, turn_id)
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, chat_message_id, started_at)
                        SELECT tenant_id, 'CHAT_TURN', turn_id, ?, 'DONE', chat_message_id, now() - make_interval(hours => ?) FROM m
                        RETURNING task_run_id\
                        """)
                .params(conversation, task, hoursAgo)
                .query(UUID.class)
                .single();
    }

    private void record(UUID line, String kind) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind)
                        SELECT tenant_id, purchase_request_id, purchase_request_line_id, ?, 'SYSTEM' FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?\
                        """)
                .params(kind, line)
                .update();
    }

    private void active(UUID conversation, String at) {
        jdbc.sql(
                        "UPDATE venfit.conversation SET last_turn_at = ?::timestamptz WHERE conversation_id = ?")
                .params(at, conversation)
                .update();
    }

    private void close(UUID line) {
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED' WHERE purchase_request_line_id = ?")
                .param(line)
                .update();
    }

    private String saved() {
        return jdbc.sql(
                        "SELECT string_agg(c::text, ',' ORDER BY conversation_id) FROM venfit.conversation c")
                .query(String.class)
                .single();
    }

    private static List<UUID> ids(Reply reply) {
        assertThat(reply.status()).isEqualTo(200);
        return texts(reply, "conversationId").stream().map(UUID::fromString).toList();
    }

    private static List<String> texts(Reply reply, String field) {
        return StreamSupport.stream(reply.data().spliterator(), false)
                .map(row -> row.path(field).asString())
                .toList();
    }

    private static void login(String empNo, Role... roles) {
        TempCommon.user = new CurrentUser(empNo, Set.of(roles));
    }

    private Reply get(String path) {
        return call(MockMvcRequestBuilders.get(URI.create(PATH + path)));
    }

    private Reply call(RequestBuilder request) {
        try {
            var response = mvc.perform(request).andReturn().getResponse();
            return new Reply(response.getStatus(), json.readTree(response.getContentAsByteArray()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
