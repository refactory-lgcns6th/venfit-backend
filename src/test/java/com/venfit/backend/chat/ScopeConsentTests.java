package com.venfit.backend.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.temp.MockAgent;
import com.venfit.backend.temp.TempCommon;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.util.RawValue;

/** U-015. 다른 고객사의 대화와 역할은 TenantIsolationTests와 RoleAccessTests가 본다. */
@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
class ScopeConsentTests {

    static final MockAgent AGENT = new MockAgent();

    static final String ASKED =
            """
            {"includedLines":[{"rawText":"비밀 씰 2개","itemName":"씰","requestedQty":"2","requestedUom":"개"},
                              {"rawText":"베어링도","itemName":"베어링","requestedQty":null,"requestedUom":null}],
             "excludedServices":["비밀 교체 작업"]}\
            """;

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

    @DynamicPropertySource
    static void agent(DynamicPropertyRegistry registry) {
        registry.add("AGENT_API_URL", AGENT::url);
        registry.add("AGENT_API_TOKEN_FILE", () -> MockAgent.tokenFile().toString());
    }

    @BeforeEach
    void requester() {
        AGENT.reset();
        login("M20101", Role.REQUESTER);
    }

    @AfterEach
    void restoreUser() {
        login("P20101", Role.BUYER);
    }

    record Turn(String conversation, String turnId, String draft) {}

    record Reply(int status, JsonNode body) {

        JsonNode data() {
            return body.path("data");
        }

        String code() {
            return status + " " + body.path("error").path("code").asString();
        }
    }

    @Test
    void agreeingFillsTheLinkedDraft(CapturedOutput logs) {
        Turn turn = ask(open(), ASKED);
        assertThat(lines(turn)).isEmpty();

        Reply agreed = consent(turn, "AGREED");
        assertThat(agreed.status()).isEqualTo(200);
        assertThat(agreed.data().path("consent").asString()).isEqualTo("AGREED");
        assertThat(agreed.data().path("purchaseRequestId").asString()).isEqualTo(turn.draft());
        assertThat(agreed.data().path("versionNo").asInt()).isEqualTo(2);
        assertThat(agreed.data().path("status").asString()).isEqualTo("ANSWER_WAIT");
        JsonNode second = agreed.data().path("lines").path(1);
        assertThat(second.path("rawText").asString()).isEqualTo("베어링도");
        assertThat(second.path("requestedQty").isNull()).isTrue();
        assertThat(second.path("missingFields").toString())
                .contains("requestedQty", "requestedUom");
        assertThat(lines(turn))
                .containsExactly(
                        "1 비밀 씰 2개|씰|2.000|개|{requestedDeliveryDate,erpItemCode}|NEEDS_ANSWER",
                        "2 베어링도|베어링|-|-|{requestedQty,requestedUom,requestedDeliveryDate,erpItemCode}|NEEDS_ANSWER");
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT s ->> 'turnId' || ' ' || (s ->> 'excludedServices') || ' ' || ((s ->> 'agreedAt')::timestamptz > now() - interval '1 minute')
                                        FROM venfit.purchase_request, jsonb_array_elements(excluded_scope) s WHERE purchase_request_id = ?::uuid\
                                        """)
                                .param(turn.draft())
                                .query(String.class)
                                .list())
                .containsExactly(turn.turnId() + " [\"비밀 교체 작업\"] true");
        assertThat(specs(turn)).containsExactly("-", "-");
        assertThat(submit(turn, 2).code()).isEqualTo("422 MISSING_REQUIRED");
        assertThat(logs.getAll()).doesNotContain("비밀");
    }

    @Test
    void specsAndMissingFieldsAreSavedAndBlockSubmission() {
        Turn turn =
                ask(
                        open(),
                        """
                        {"includedLines":[{"rawText":"씰 내경 30","itemName":"씰","requestedQty":2,"requestedUom":"개",
                           "specs":{"category":["씰"],"specList":[{"specName":" 내경 ","unit":"mm","value":30}]},"missingFields":["specs"]},
                          {"rawText":"베어링","specs":null,"missingFields":null}],
                         "excludedServices":["교체"]}\
                        """);

        Reply agreed = consent(turn, "AGREED");

        assertThat(agreed.status()).isEqualTo(200);
        assertThat(agreed.data().path("lines").path(0).path("missingFields").toString())
                .contains("specs");
        assertThat(specs(turn))
                .containsExactly(
                        "{\"category\": [\"씰\"], \"specList\": [{\"unit\": \"mm\", \"value\": 30, \"specName\": \"내경\"}]}",
                        "-");
        Reply submitted = submit(turn, 2);
        assertThat(submitted.code()).isEqualTo("422 MISSING_REQUIRED");
        assertThat(submitted.body().toString()).contains("specs");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"specs\":\"내경 30\"",
                "\"specs\":{\"specList\":[null]}",
                "\"specs\":{\"specList\":[{\"value\":1}]}",
                "\"specs\":{\"specList\":[{\"specName\":\"내경\",\"value\":1},{\"specName\":\" 내경\",\"value\":2}]}",
                "\"specs\":{\"specList\":[{\"specName\":\"내경\",\"value\":{\"a\":1}}]}",
                "\"specs\":{\"specList\":[{\"specName\":\"내경\",\"value\":1,\"categorical\":\"A\"}]}",
                "\"specs\":{\"specList\":[{\"specName\":\"내경\",\"minValue\":2,\"maxValue\":1}]}",
                "\"specs\":{\"specList\":[{\"specName\":\"내경\",\"unit\":\"mm\"}]}",
                "\"specs\":{\"category\":[\"씰\\u0000\"]}",
                "\"missingFields\":\"specs\"",
                "\"missingFields\":[null]",
                "\"missingFields\":[\"rawText\"]",
                "\"itemName\":\"씰\",\"missingFields\":[\"itemName\"]"
            })
    void aMalformedSpecOrMissingFieldSavesNothing(String fields) {
        // 앞의 정상 행도 저장하지 않는다
        Turn turn =
                ask(
                        open(),
                        "{\"includedLines\":[{\"rawText\":\"베어링\"},{\"rawText\":\"씰\","
                                + fields
                                + "}],\"excludedServices\":[\"교체\"]}");

        assertThat(consent(turn, "AGREED").code()).isEqualTo("404 NOT_FOUND");
        assertThat(lines(turn)).isEmpty();
        assertThat(draft(turn)).isEqualTo("DRAFTING 1 -");
    }

    private List<String> specs(Turn turn) {
        return jdbc.sql(
                        "SELECT COALESCE(specs::text, '-') FROM venfit.purchase_request_line WHERE purchase_request_id = ?::uuid ORDER BY line_no")
                .param(turn.draft())
                .query(String.class)
                .list();
    }

    @Test
    void decliningChangesNothingAndMayBeFollowedByConsent() {
        Turn turn = ask(open(), ASKED);
        Reply declined = consent(turn, "DECLINED");
        assertThat(declined.status()).isEqualTo(200);
        assertThat(declined.data().toString()).isEqualTo("{\"consent\":\"DECLINED\",\"lines\":[]}");
        assertThat(lines(turn)).isEmpty();
        assertThat(draft(turn)).isEqualTo("DRAFTING 1 -");

        assertThat(consent(turn, "AGREED").data().path("versionNo").asInt()).isEqualTo(2);
    }

    @Test
    void sendingAgainReturnsTheFirstDraft() {
        Turn turn = ask(open(), ASKED);
        Reply first = consent(turn, "AGREED");
        assertThat(consent(turn, "AGREED").body()).isEqualTo(first.body());
        // 동의한 뒤의 거절도 처음 결과를 바꾸지 않는다
        assertThat(consent(turn, "DECLINED").body()).isEqualTo(first.body());

        // 그사이 행이 지워지고 취소됐어도 다시 넣지 않는다
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now() WHERE purchase_request_id = ?::uuid AND line_no = 1")
                .param(turn.draft())
                .update();
        change(turn, "status = 'CANCELLED', version = 5");
        Reply later = consent(turn, "AGREED");
        assertThat(later.data().path("purchaseRequestId").asString()).isEqualTo(turn.draft());
        assertThat(later.data().path("versionNo").asInt()).isEqualTo(5);
        assertThat(later.data().path("lines").size()).isEqualTo(1);
        assertThat(lines(turn)).hasSize(2);
    }

    /** 저장된 질문이 지금 기준에 맞지 않아도 이미 한 동의는 처음 결과를 돌려준다. */
    @Test
    void sendingAgainDoesNotCheckTheQuestionAgain() {
        Turn turn = ask(open(), ASKED);
        Reply first = consent(turn, "AGREED");
        int changed =
                jdbc.sql(
                                "UPDATE venfit.chat_message SET ui_payload = replace(ui_payload::text, 'rawText', 'oldText')::jsonb WHERE turn_id = ?::uuid AND ui_payload::text LIKE '%rawText%'")
                        .param(turn.turnId())
                        .update();
        assertThat(changed).isEqualTo(1);

        assertThat(consent(turn, "AGREED").body()).isEqualTo(first.body());
        assertThat(lines(turn)).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUBMITTING", "CANCELLED"})
    void aDraftThatCanNoLongerChangeTakesNoConsent(String status) {
        Turn first = ask(open(), ASKED);
        consent(first, "AGREED");
        Turn turn = ask(first.conversation(), ASKED);
        change(turn, "status = '" + status + "'");
        String draft = draft(turn);
        List<String> lines = lines(turn);

        assertThat(consent(turn, "AGREED").code()).isEqualTo("409 DRAFT_NOT_EDITABLE");
        assertThat(draft(turn)).isEqualTo(draft).startsWith(status + " 2 [");
        assertThat(lines(turn)).isEqualTo(lines).hasSize(2);
        // 이미 동의한 턴은 그대로 처음 초안을 돌려준다
        assertThat(consent(first, "AGREED").data().path("purchaseRequestId").asString())
                .isEqualTo(turn.draft());
    }

    @Test
    void consentsAtTheSameTimeFillOnce() throws Exception {
        Turn turn = ask(open(), ASKED);
        var together =
                List.of(1, 2, 3, 4).stream()
                        .map(n -> CompletableFuture.supplyAsync(() -> consent(turn, "AGREED")))
                        .toList();
        for (var reply : together) {
            assertThat(reply.get(10, TimeUnit.SECONDS).data().path("versionNo").asInt())
                    .isEqualTo(2);
        }
        assertThat(lines(turn)).hasSize(2);
    }

    /** 다음 턴은 같은 초안을 받는다. T-03으로 고친 뒤 다시 동의해도 앞의 행은 그대로다. */
    @Test
    void theConversationGoesOnWithTheSameDraft() throws Exception {
        Turn turn = ask(open(), ASKED);
        consent(turn, "AGREED");
        Turn next = ask(turn.conversation(), ASKED);
        assertThat(next.draft()).isEqualTo(turn.draft());
        assertThat(AGENT.calls.getLast().body().path("draftVersionNo").asInt()).isEqualTo(2);

        String line =
                jdbc.sql(
                                "SELECT purchase_request_line_id::text FROM venfit.purchase_request_line WHERE purchase_request_id = ?::uuid AND line_no = 2")
                        .param(turn.draft())
                        .query(String.class)
                        .single();
        UUID run = UUID.fromString(AGENT.calls.getLast().body().path("taskRunId").asString());
        Reply saved =
                call(
                        put("/tools/v1/purchase-requests/" + turn.draft() + "/draft")
                                .requestAttr(ToolRun.NAME, new ToolRun(run, "CHAT", "M20101"))
                                .header("X-Pr-Id", turn.draft())
                                .header("X-Pr-Line-Id", line)
                                .header("If-Match", "2"),
                        """
                        {"versionNo":2,"lines":[{"lineNo":2,"rawText":"3개","requestedQty":3,"requestedUom":"EA","missingFields":[]}]}\
                        """);
        assertThat(saved.data().path("versionNo").asInt()).isEqualTo(3);

        assertThat(consent(next, "AGREED").data().path("lines").path(0).path("lineNo").asInt())
                .isEqualTo(3);
        assertThat(lines(turn))
                .hasSize(4)
                .contains("2 베어링도|베어링|3.000|EA|{requestedDeliveryDate,erpItemCode}|NEEDS_ANSWER");
        // 앞 턴의 재전송은 앞 턴의 행만 돌려준다
        assertThat(consent(turn, "AGREED").data().path("lines").size()).isEqualTo(2);
    }

    @Test
    void onlyAnOwnTurnThatAskedCanBeAnswered() {
        Turn turn = ask(open(), ASKED);
        String other = open();
        assertThat(consent(new Turn(other, turn.turnId(), null), "AGREED").code())
                .isEqualTo("404 NOT_FOUND");
        String unknown = UUID.randomUUID().toString();
        assertThat(consent(new Turn(turn.conversation(), unknown, null), "AGREED").code())
                .isEqualTo("404 NOT_FOUND");
        assertThat(consent(ask(other, null), "AGREED").code()).isEqualTo("404 NOT_FOUND");
        assertThat(consent(turn, "MAYBE").code()).isEqualTo("422 VALIDATION_FAILED");

        login("M20102", Role.REQUESTER);
        assertThat(consent(turn, "AGREED").code()).isEqualTo("404 NOT_FOUND");
        login("M20101", Role.BUYER);
        assertThat(consent(turn, "AGREED").code()).isEqualTo("403 FORBIDDEN");

        login("M20101", Role.REQUESTER);
        jdbc.sql("UPDATE venfit.conversation SET last_turn_at = now() - interval '90 days'")
                .update();
        assertThat(consent(turn, "AGREED").code()).isEqualTo("410 RETENTION_EXPIRED");
        assertThat(lines(turn)).isEmpty();
    }

    @Test
    void aBackslashFollowedByU0000IsOrdinaryText() {
        Turn turn =
                ask(
                        open(),
                        "{\"includedLines\":[{\"rawText\":\"씰\\\\u0000\"}],\"excludedServices\":[\"교체\\\\u0000\"]}");

        assertThat(consent(turn, "AGREED").status()).isEqualTo(200);

        assertThat(lines(turn)).singleElement().asString().startsWith("1 씰\\u0000|");
        assertThat(
                        jdbc.sql(
                                        "SELECT excluded_scope #>> '{0,excludedServices,0}' FROM venfit.purchase_request WHERE purchase_request_id = ?::uuid")
                                .param(turn.draft())
                                .query(String.class)
                                .single())
                .isEqualTo("교체\\u0000");
    }

    /** 중복 키는 마지막 값만 저장하므로 덮인 값은 보지 않는다. */
    @Test
    void onlyTheLastValueOfADuplicateKeyIsChecked() {
        Turn kept = ask(open(), new RawValue(duplicated("씰\\u0000", "씰")));
        assertThat(consent(kept, "AGREED").status()).isEqualTo(200);
        assertThat(lines(kept)).singleElement().asString().startsWith("1 씰|");

        Turn refused = ask(open(), new RawValue(duplicated("씰", "씰\\u0000")));
        assertThat(consent(refused, "AGREED").code()).isEqualTo("404 NOT_FOUND");
        assertThat(lines(refused)).isEmpty();
    }

    private static String duplicated(String first, String last) {
        return "{\"includedLines\":[{\"rawText\":\"%s\",\"rawText\":\"%s\"}],\"excludedServices\":[\"교체\"]}"
                .formatted(first, last);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"includedLines\":[],\"excludedServices\":[\"교체\"]}",
                "{\"includedLines\":[{\"rawText\":\"씰\"}],\"excludedServices\":[]}",
                "{\"includedLines\":[{\"itemName\":\"씰\"}],\"excludedServices\":[\"교체\"]}",
                "{\"includedLines\":[{\"rawText\":\"씰\",\"requestedQty\":\"두 개\"}],\"excludedServices\":[\"교체\"]}",
                "{\"includedLines\":[{\"rawText\":\"씰\",\"requestedQty\":\"-1\"}],\"excludedServices\":[\"교체\"]}",
                "{\"includedLines\":[{\"rawText\":\"씰\\u0000\"}],\"excludedServices\":[\"교체\"]}"
            })
    void aMalformedQuestionIsNotAnswered(String asked) {
        Turn turn = ask(open(), asked);
        assertThat(consent(turn, "AGREED").code()).isEqualTo("404 NOT_FOUND");
        assertThat(lines(turn)).isEmpty();
    }

    /** 메시지를 보내 답변까지 저장한다. asked가 있으면 답변에 동의 요청을 넣는다. */
    private Turn ask(String conversation, String asked) {
        return ask(conversation, asked == null ? null : json.readValue(asked, Map.class));
    }

    private Turn ask(String conversation, Object asked) {
        AGENT.script =
                (turn, stream) -> {
                    stream.event("message.delta", Map.of("text", "용역을 빼도 될까요?"));
                    if (asked != null) {
                        stream.event("scope.consent.required", asked);
                    }
                    stream.event("turn.completed", Map.of());
                };
        String key = UUID.randomUUID().toString();
        try {
            mvc.perform(
                            post("/api/v1/chat/sessions/" + conversation + "/messages")
                                    .header("Idempotency-Key", key)
                                    .contentType("application/json")
                                    .content(
                                            json.writeValueAsString(
                                                    Map.of(
                                                            "clientMessageId",
                                                            key,
                                                            "text",
                                                            "씰 교체"))))
                    .andReturn();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        JsonNode sent = AGENT.calls.getLast().body();
        return new Turn(
                conversation,
                sent.path("turnId").asString(),
                sent.path("purchaseRequestId").asString());
    }

    private String open() {
        return call(post("/api/v1/chat/sessions"), "{\"channel\":\"REQUESTER\"}")
                .data()
                .path("conversationId")
                .asString();
    }

    private Reply consent(Turn turn, String consent) {
        return call(
                post("/api/v1/chat/sessions/" + turn.conversation() + "/scope-consent"),
                "{\"turnId\":\"" + turn.turnId() + "\",\"consent\":\"" + consent + "\"}");
    }

    private Reply submit(Turn turn, int version) {
        return call(
                post("/api/v1/purchase-requests/" + turn.draft() + "/submit")
                        .header("Idempotency-Key", UUID.randomUUID().toString().replace("-", "")),
                "{\"confirmedVersionNo\":" + version + "}");
    }

    private Reply call(MockHttpServletRequestBuilder request, String body) {
        try {
            var response =
                    mvc.perform(request.contentType("application/json").content(body))
                            .andReturn()
                            .getResponse();
            return new Reply(response.getStatus(), json.readTree(response.getContentAsString()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> lines(Turn turn) {
        return jdbc.sql(
                        """
                        SELECT line_no || ' ' || concat_ws('|', raw_text, item_name, COALESCE(requested_qty::text, '-'), COALESCE(requested_uom, '-'), missing_fields::text, line_status)
                        FROM venfit.purchase_request_line WHERE purchase_request_id = ?::uuid ORDER BY line_no\
                        """)
                .param(turn.draft())
                .query(String.class)
                .list();
    }

    private String draft(Turn turn) {
        return jdbc.sql(
                        "SELECT status || ' ' || version || ' ' || COALESCE(excluded_scope::text, '-') FROM venfit.purchase_request WHERE purchase_request_id = ?::uuid")
                .param(turn.draft())
                .query(String.class)
                .single();
    }

    private void change(Turn turn, String columns) {
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET "
                                + columns
                                + " WHERE purchase_request_id = ?::uuid")
                .param(turn.draft())
                .update();
    }

    private static void login(String empNo, Role... roles) {
        TempCommon.user = new CurrentUser(empNo, Set.of(roles));
    }
}
