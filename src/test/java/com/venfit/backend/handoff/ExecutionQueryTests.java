package com.venfit.backend.handoff;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class ExecutionQueryTests {

    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @BeforeEach
    void reset() {
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @AfterEach
    void restore() {
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @Test
    void u117FiltersByOwnershipTargetStatusCursorHidesResultAndUnassignedPrFromBuyer()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        OffsetDateTime t = OffsetDateTime.of(2026, 12, 25, 3, 0, 0, 0, ZoneOffset.UTC);

        // 1) PURCHASE_REQUEST 실행(P20101 담당)
        UUID execPr =
                jdbc.sql(
                                """
                                INSERT INTO venfit.execution (
                                    tenant_id, action, target_type, target_id, request_key, payload_hash,
                                    status, external_ref, result, started_at, actor, created_at
                                ) VALUES (?, 'ERP_PR_CREATE', 'PURCHASE_REQUEST', ?, 'k-pr', 'h1',
                                          'SUCCEEDED', '0010001046', '{"secret":"hide-me"}'::jsonb, ?, 'M20101', ?)
                                RETURNING execution_id\
                                """)
                        .params(HandoffFixtures.TENANT, HandoffFixtures.PR, t, t)
                        .query(UUID.class)
                        .single();

        // 2) 메일 초안 DRAFT_VERSION 실행(P20101 담당 -> rfq_vendor -> rfq -> line -> pr)
        UUID mailDraftId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no)
                                VALUES (?, 'RFQ_MAIL', ?, 'DONE', 1) RETURNING draft_id\
                                """)
                        .params(HandoffFixtures.TENANT, setup.rv14())
                        .query(UUID.class)
                        .single();
        UUID mailDvId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                                VALUES (?, ?, 1, '{}'::jsonb, 'h2') RETURNING draft_version_id\
                                """)
                        .params(HandoffFixtures.TENANT, mailDraftId)
                        .query(UUID.class)
                        .single();
        UUID execMail =
                jdbc.sql(
                                """
                                INSERT INTO venfit.execution (
                                    tenant_id, action, target_type, target_id, request_key, payload_hash,
                                    status, external_ref, result, started_at, actor, created_at
                                ) VALUES (?, 'MAIL_SEND', 'DRAFT_VERSION', ?, 'k-mail', 'h2',
                                          'UNKNOWN', 'msg-1', '{"raw":"hidden"}'::jsonb, ?, 'P20101', ?)
                                RETURNING execution_id\
                                """)
                        .params(
                                HandoffFixtures.TENANT,
                                mailDvId,
                                t.plusSeconds(10),
                                t.plusSeconds(10))
                        .query(UUID.class)
                        .single();

        // 3) ERP 전송 묶음 DRAFT_VERSION 실행(P20101 담당 -> line -> pr)
        UUID transferDraftId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, status, current_version_no)
                                VALUES (?, 'ERP_TRANSFER', ?, 'DONE', 1) RETURNING draft_id\
                                """)
                        .params(HandoffFixtures.TENANT, HandoffFixtures.LINE)
                        .query(UUID.class)
                        .single();
        UUID transferDvId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                                VALUES (?, ?, 1, '{}'::jsonb, 'h3') RETURNING draft_version_id\
                                """)
                        .params(HandoffFixtures.TENANT, transferDraftId)
                        .query(UUID.class)
                        .single();
        UUID execTransfer =
                jdbc.sql(
                                """
                                INSERT INTO venfit.execution (
                                    tenant_id, action, target_type, target_id, request_key, payload_hash,
                                    status, started_at, actor, created_at
                                ) VALUES (?, 'ERP_QUOTE_TRANSFER', 'DRAFT_VERSION', ?, 'k-tr', 'h3',
                                          'FAILED', ?, 'P20101', ?)
                                RETURNING execution_id\
                                """)
                        .params(
                                HandoffFixtures.TENANT,
                                transferDvId,
                                t.plusSeconds(20),
                                t.plusSeconds(20))
                        .query(UUID.class)
                        .single();

        // 4) 담당자 없는 미등록 구매요청의 실행(BUYER에게는 보이지 않고 ADMIN·OPERATOR에게만 보임)
        UUID unassignedPr =
                jdbc.sql(
                                """
                                INSERT INTO venfit.purchase_request (
                                    tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key
                                ) VALUES (?, '10000000-0000-4000-8000-0000000000f1', 'M20101', NULL, 'DRAFTING', 'unassigned-k')
                                RETURNING purchase_request_id\
                                """)
                        .params(HandoffFixtures.TENANT)
                        .query(UUID.class)
                        .single();
        UUID execUnassigned =
                jdbc.sql(
                                """
                                INSERT INTO venfit.execution (
                                    tenant_id, action, target_type, target_id, request_key, payload_hash,
                                    status, started_at, actor, created_at
                                ) VALUES (?, 'ERP_PR_CREATE', 'PURCHASE_REQUEST', ?, 'k-unassigned', 'h4',
                                          'STARTED', ?, 'M20101', ?)
                                RETURNING execution_id\
                                """)
                        .params(
                                HandoffFixtures.TENANT,
                                unassignedPr,
                                t.plusSeconds(30),
                                t.plusSeconds(30))
                        .query(UUID.class)
                        .single();

        // 담당 BUYER(P20101): 본인 담당 3건만 최신순 조회, result 필드 미노출
        String p1 =
                mvc.perform(get("/api/v1/executions").param("limit", "2"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.length()").value(2))
                        .andExpect(jsonPath("$.data[0].executionId").value(execTransfer.toString()))
                        .andExpect(jsonPath("$.data[1].executionId").value(execMail.toString()))
                        .andExpect(jsonPath("$.data[1].result").doesNotExist())
                        .andExpect(jsonPath("$.meta.nextCursor").value(execMail.toString()))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String cursor = json.readTree(p1).path("meta").path("nextCursor").asString();

        mvc.perform(get("/api/v1/executions").param("limit", "2").param("cursor", cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].executionId").value(execPr.toString()))
                .andExpect(jsonPath("$.data[0].result").doesNotExist())
                .andExpect(jsonPath("$.meta.nextCursor").doesNotExist());

        // 필터: targetType, targetId, status
        mvc.perform(
                        get("/api/v1/executions")
                                .param("targetType", "DRAFT_VERSION")
                                .param("targetId", mailDvId.toString())
                                .param("status", "UNKNOWN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].executionId").value(execMail.toString()));

        // 다른 BUYER(P99999): 0건
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(get("/api/v1/executions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        // ADMIN·OPERATOR: 미배정 PR 포함 전체 4건 조회
        TempCommon.user = new CurrentUser("A00001", Set.of(Role.ADMIN));
        mvc.perform(get("/api/v1/executions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].executionId").value(execUnassigned.toString()));

        TempCommon.user = new CurrentUser("OP0001", Set.of(Role.OPERATOR));
        mvc.perform(get("/api/v1/executions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(4));

        // 없는 커서는 빈 목록
        mvc.perform(get("/api/v1/executions").param("cursor", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        // 모르는 값·잘못된 UUID -> 400 INVALID_QUERY
        mvc.perform(get("/api/v1/executions").param("targetType", "INVALID"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));
        mvc.perform(get("/api/v1/executions").param("status", "INVALID"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));
        mvc.perform(get("/api/v1/executions").param("targetId", "not-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));

        // 권한: REQUESTER 403
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(get("/api/v1/executions")).andExpect(status().isForbidden());
    }
}
