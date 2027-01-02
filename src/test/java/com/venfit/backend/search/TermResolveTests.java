package com.venfit.backend.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.rfq.RfqApiTest;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** T-01 표현 검색. */
@IntegrationTest
class TermResolveTests extends RfqApiTest {

    private static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
    private static final UUID LINE_ID = UUID.fromString(LINE);
    private static final UUID TERM_ITEM = UUID.fromString("11111111-1111-4111-8111-111111111101");
    private static final UUID TERM_SPEC = UUID.fromString("11111111-1111-4111-8111-111111111102");

    @MockitoBean TermEmbeddings embeddings;
    @MockitoBean SearchClient search;

    @BeforeEach
    void setupTermFixture() {
        when(embeddings.configured()).thenReturn(true);
        when(embeddings.modelId()).thenReturn("amazon.titan-embed-text-v2:0");
        when(embeddings.dimension()).thenReturn(4);
        when(embeddings.embed(any())).thenReturn(new double[] {0.1, 0.2, 0.3, 0.4});

        jdbc.sql(
                        """
                        INSERT INTO common_mirror.source (source_id, source_name)
                        VALUES (9001, '테스트 카탈로그')
                        ON CONFLICT DO NOTHING\
                        """)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.expression (term_id, source_id, expression_type, raw_text, context, definition)
                        VALUES (?, 9001, 'item', 'SOL VV', '{}'::jsonb, '솔레노이드 밸브 전자석 제어 부품'),
                               (?, 9001, 'spec_name', '구경', '{}'::jsonb, '밸브 연결부 지름')
                        ON CONFLICT DO NOTHING\
                        """)
                .params(TERM_ITEM, TERM_SPEC)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.app_config (config_key, tenant_id, value)
                        VALUES ('mirror/applied/elasticsearch', ?, '{"bundle_version": 47, "model_id": "amazon.titan-embed-text-v2:0", "dimension": 4}'::jsonb),
                               ('mirror/applied/aurora', ?, '{"bundle_version": 47}'::jsonb)
                        ON CONFLICT (config_key) DO UPDATE SET value = EXCLUDED.value\
                        """)
                .params(TENANT, TENANT)
                .update();
    }

    @Test
    void returnsCandidatesInScoreOrderAndFiltersByExpressionType() throws Exception {
        when(search.search(eq("venfit-term-embedding"), any()))
                .thenReturn(
                        json.readTree(
                                """
                                {"responses":[{"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[
                                  {"_score":0.82,"_source":{"term_id":"%s"}},
                                  {"_score":0.95,"_source":{"term_id":"%s"}}
                                ]}}]}
                                """
                                        .formatted(TERM_SPEC, TERM_ITEM)));

        UUID run = systemRun("VENDOR_RECOMMEND");
        mvc.perform(
                        resolveCall(
                                run,
                                "recommendation",
                                """
                                {"text":"솔레노이드 밸브","context":"유공압 제어","limit":5}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bundleVersion").value(47))
                .andExpect(jsonPath("$.data.candidates.length()").value(2))
                .andExpect(jsonPath("$.data.candidates[0].termId").value(TERM_ITEM.toString()))
                .andExpect(jsonPath("$.data.candidates[0].rawText").value("SOL VV"))
                .andExpect(jsonPath("$.data.candidates[0].expressionType").value("item"))
                .andExpect(jsonPath("$.data.candidates[0].score").value(0.95))
                .andExpect(jsonPath("$.data.candidates[1].termId").value(TERM_SPEC.toString()));

        mvc.perform(
                        resolveCall(
                                run,
                                "recommendation",
                                """
                                {"text":"구경","expressionType":"spec_name","limit":1}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.candidates.length()").value(1))
                .andExpect(jsonPath("$.data.candidates[0].termId").value(TERM_SPEC.toString()));

        var requests = ArgumentCaptor.forClass(byte[].class);
        verify(search, times(2)).search(eq("venfit-term-embedding"), requests.capture());
        var queries =
                requests.getAllValues().stream()
                        .map(bytes ->
                                json.readTree(
                                                new String(bytes, StandardCharsets.UTF_8)
                                                        .split("\n")[1])
                                        .path("knn"))
                        .toList();
        assertThat(queries.getFirst().has("filter")).isFalse();
        assertThat(queries.getLast().at("/filter/term/expression_type").asString())
                .isEqualTo("spec_name");
        assertThat(queries.getLast().path("k").asInt()).isOne();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"bundle_version\":48,\"model_id\":\"m\",\"dimension\":4}",
                "{\"bundle_version\":\"wrong\"}",
                "{\"bundle_version\":47}",
                "{\"bundle_version\":47,\"dimension\":4}",
                "{\"bundle_version\":47,\"model_id\":\"m\"}",
                "{\"bundle_version\":47,\"model_id\":\"m\",\"dimension\":\"wrong\"}",
                "{\"bundle_version\":47,\"model_id\":\"m\",\"dimension\":0}",
                "{\"bundle_version\":47,\"model_id\":\"m\",\"dimension\":4294967300}"
            })
    void rejectsInconsistentMirrorBeforeEmbedding(String meta) throws Exception {
        jdbc.sql(
                        "UPDATE venfit.app_config SET value = ?::jsonb WHERE config_key = 'mirror/applied/elasticsearch'")
                .param(meta)
                .update();
        mvc.perform(
                        resolveCall(
                                systemRun("VENDOR_RECOMMEND"),
                                "recommendation",
                                "{\"text\":\"밸브\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SEARCH_UNAVAILABLE"));
        verify(embeddings, never()).embed(any());
    }

    @Test
    void rejectsDifferentModelBeforeEmbedding() throws Exception {
        when(embeddings.modelId()).thenReturn("different");
        mvc.perform(
                        resolveCall(
                                systemRun("VENDOR_RECOMMEND"),
                                "recommendation",
                                "{\"text\":\"밸브\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("EMBEDDING_MODEL_MISMATCH"));
        verify(embeddings, never()).embed(any());
    }

    @Test
    void returnsEmptyListAndRejectsModelMismatchInvalidInputOrDisallowedCaller() throws Exception {
        when(search.search(eq("venfit-term-embedding"), any()))
                .thenReturn(
                        json.readTree(
                                """
                                {"responses":[{"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[]}}]}
                                """));

        UUID recommendRun = systemRun("VENDOR_RECOMMEND");
        mvc.perform(resolveCall(recommendRun, "recommendation", "{\"text\":\"없는 품목\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bundleVersion").value(47))
                .andExpect(jsonPath("$.data.candidates").isEmpty());

        mvc.perform(resolveCall(recommendRun, "recommendation", "{\"text\":\" \"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        mvc.perform(
                        resolveCall(
                                recommendRun,
                                "recommendation",
                                "{\"text\":\"밸브\",\"expressionType\":\"unknown\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        ToolCallers callers =
                TermToolController.class
                        .getDeclaredMethod("resolve", UUID.class, TermResolutions.Request.class)
                        .getAnnotation(ToolCallers.class);
        assertThat(callers.value()).containsExactly(Agent.RECOMMENDATION, Agent.QUOTATION);
        assertThat(callers.systemTasks()).containsExactly("VENDOR_RECOMMEND");

        when(embeddings.dimension()).thenReturn(512);
        mvc.perform(resolveCall(recommendRun, "recommendation", "{\"text\":\"밸브\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("EMBEDDING_MODEL_MISMATCH"));

        when(embeddings.dimension()).thenReturn(4);
        when(search.search(eq("venfit-term-embedding"), any()))
                .thenReturn(
                        json.readTree(
                                """
                                {"responses":[{"timed_out":false,"_shards":{"failed":1},"hits":{"hits":[]}}]}
                                """));
        mvc.perform(resolveCall(recommendRun, "recommendation", "{\"text\":\"밸브\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SEARCH_UNAVAILABLE"));

        when(search.search(eq("venfit-term-embedding"), any()))
                .thenReturn(
                        json.readTree(
                                """
                                {"responses":[{"timed_out":false,"_shards":{"failed":0},"hits":{"hits":[{"_score":0.9,"_source":{}}]}}]}
                                """));
        mvc.perform(resolveCall(recommendRun, "recommendation", "{\"text\":\"밸브\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SEARCH_UNAVAILABLE"));

        when(embeddings.configured()).thenReturn(false);
        mvc.perform(resolveCall(recommendRun, "recommendation", "{\"text\":\"밸브\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SEARCH_UNAVAILABLE"));
    }

    private UUID systemRun(String task) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, purchase_request_line_id, actor, started_at)
                        VALUES (?, 'ERP_EVENT', ?, ?, 'RUNNING', (SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?), ?, 'SYSTEM', now())
                        RETURNING task_run_id\
                        """)
                .params(TENANT, "evt-" + UUID.randomUUID(), task, LINE_ID, LINE_ID)
                .query(UUID.class)
                .single();
    }

    private MockHttpServletRequestBuilder resolveCall(UUID run, String agent, String body) {
        return post("/tools/v1/terms/resolve")
                .with(r -> {
                    r.setLocalPort(8081);
                    return r;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer agent-token")
                .header("X-Run-Id", run)
                .header("X-Agent-Id", agent)
                .header("X-Pr-Line-Id", LINE)
                .content(body);
    }
}
