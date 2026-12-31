package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class CodeMappingTests {

    @Autowired CodeMappings codeMappings;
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
    void u132ListsWithCursorFiltersSoftDeleteAndComputesVendorAndItemCandidatesWithoutAutoConfirm()
            throws Exception {
        UUID term1 = UUID.fromString("20000000-0000-4000-8000-000000000001");
        UUID term2 = UUID.fromString("20000000-0000-4000-8000-000000000002");
        UUID catTerm = UUID.fromString("20000000-0000-4000-8000-000000000003");
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.expression (term_id, source_id, expression_type, raw_text, context, definition)
                        VALUES (?, 900000001, 'item', '글라스 리프트 핀', '{"domain":"CVD"}'::jsonb, 'CVD용 핀'),
                               (?, 900000001, 'item', '글라스 리프트 핀', '{"domain":"ETCH"}'::jsonb, 'ETCH용 핀'),
                               (?, 900000001, 'category', '글라스 리프트 핀', '{}'::jsonb, '카테고리')\
                        """)
                .params(term1, term2, catTerm)
                .update();

        OffsetDateTime t = OffsetDateTime.of(2026, 12, 25, 2, 0, 0, 0, ZoneOffset.UTC);
        // 거래처 후보 1건(공백·주식회사·(주)·㈜ 무시 비교) - 1건이어도 자동 확정하지 않는다.
        UUID vendorMapId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, status, created_at)
                                VALUES (?, 'ERP_VENDOR_CODE', 'V99', '주식회사 (주) 유니 진공 ㈜', 'CANDIDATE', ?)
                                RETURNING tenant_code_map_id\
                                """)
                        .params(HandoffFixtures.TENANT, t)
                        .query(UUID.class)
                        .single();

        // 품목 후보 2건(expression_type='item'만)
        UUID itemMapId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, status, created_at)
                                VALUES (?, 'ERP_ITEM_CODE', 'MAT-999', '글라스 리프트 핀', 'CANDIDATE', ?)
                                RETURNING tenant_code_map_id\
                                """)
                        .params(HandoffFixtures.TENANT, t.plusSeconds(10))
                        .query(UUID.class)
                        .single();

        // soft-deleted 항목은 제외
        jdbc.sql(
                        """
                        INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, status, deleted_at, created_at)
                        VALUES (?, 'ERP_VENDOR_CODE', 'V-DEL', '유니진공', 'CANDIDATE', now(), ?)\
                        """)
                .params(HandoffFixtures.TENANT, t.plusSeconds(20))
                .update();

        // 기본 status=CANDIDATE, 최신순 페이징(limit=1) + 다른 BUYER도 고객사 전체 자료라 조회 가능
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        String page1 =
                mvc.perform(get("/api/v1/erp-code-mappings").param("limit", "1"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.length()").value(1))
                        .andExpect(
                                jsonPath("$.data[0].tenantCodeMapId").value(itemMapId.toString()))
                        .andExpect(jsonPath("$.data[0].mapKind").value("ERP_ITEM_CODE"))
                        .andExpect(jsonPath("$.data[0].candidates.length()").value(2))
                        .andExpect(
                                jsonPath("$.data[0].candidates[0].termId").value(term1.toString()))
                        .andExpect(jsonPath("$.data[0].candidates[0].rawText").value("글라스 리프트 핀"))
                        .andExpect(jsonPath("$.data[0].candidates[0].context.domain").value("CVD"))
                        .andExpect(jsonPath("$.meta.nextCursor").value(itemMapId.toString()))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String cursor = json.readTree(page1).path("meta").path("nextCursor").asString();

        mvc.perform(get("/api/v1/erp-code-mappings").param("limit", "1").param("cursor", cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].tenantCodeMapId").value(vendorMapId.toString()))
                .andExpect(jsonPath("$.data[0].candidates.length()").value(1))
                .andExpect(jsonPath("$.data[0].candidates[0].vendorId").value(1014))
                .andExpect(jsonPath("$.data[0].candidates[0].name").value("유니진공"))
                .andExpect(jsonPath("$.meta.nextCursor").doesNotExist());

        // 후보가 1건이어도 자동 확정되지 않았음을 확인
        assertThat(
                        jdbc.sql(
                                        "SELECT status FROM venfit.tenant_code_map WHERE tenant_code_map_id = ?")
                                .param(vendorMapId)
                                .query(String.class)
                                .single())
                .isEqualTo("CANDIDATE");

        // 없는 커서는 빈 목록
        mvc.perform(get("/api/v1/erp-code-mappings").param("cursor", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        // 잘못된 status, mapKind, cursor, limit -> 400 INVALID_QUERY
        mvc.perform(get("/api/v1/erp-code-mappings").param("status", "UNKNOWN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));
        mvc.perform(get("/api/v1/erp-code-mappings").param("mapKind", "BAD"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));
        mvc.perform(get("/api/v1/erp-code-mappings").param("cursor", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));

        // 권한: REQUESTER/ADMIN 403
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(get("/api/v1/erp-code-mappings")).andExpect(status().isForbidden());
        TempCommon.user = new CurrentUser("A00001", Set.of(Role.ADMIN));
        mvc.perform(get("/api/v1/erp-code-mappings")).andExpect(status().isForbidden());
    }

    /** 개발 DB 시드에도 같은 이름의 업체가 있어 시험이 넣은 번호만 본다. */
    @ParameterizedTest
    @Transactional
    @CsvSource({
        "SMC, '1201,1202'",
        "smc, '1201,1202'",
        "ＳＭＣ, '1201,1202'",
        "(주)티테크, '1203,1204,1205,1206,1207,1208'",
        "(주) 티테크, '1203,1204,1205,1206,1207,1208'",
        "（주）티테크, '1203,1204,1205,1206,1207,1208'",
        "티\u3000테크, '1203,1204,1205,1206,1207,1208'",
        "㈜티테크, '1203,1204,1205,1206,1207,1208'",
        "티테크(유), '1203,1204,1205,1206,1207,1208'",
        "(주), ''"
    })
    void u132FindsVendorsWrittenDifferently(String sourceText, String expected) throws Exception {
        vendors(
                1201,
                "SMC",
                "smc",
                "(주) 티테크",
                "(주)티테크",
                "（주）티테크",
                "티\u3000테크",
                "㈜티테크",
                "(유)티테크",
                "㈜");
        assertThat(
                        candidates(sourceText).stream()
                                .filter(id -> id > 1200)
                                .map(String::valueOf)
                                .collect(Collectors.joining(",")))
                .isEqualTo(expected);
    }

    @Test
    @Transactional
    void u132ShowsTheFirstTenVendorsInOrder() throws Exception {
        vendors(1201, Collections.nCopies(12, "한도시험업체").toArray(String[]::new));
        assertThat(candidates("한도시험업체"))
                .containsExactlyElementsOf(LongStream.rangeClosed(1201, 1210).boxed().toList());
        assertThat(
                        jdbc.sql(
                                        "SELECT status FROM venfit.tenant_code_map WHERE source_key = 'V77'")
                                .query(String.class)
                                .single())
                .isEqualTo("CANDIDATE");
    }

    private void vendors(long firstId, String... names) {
        for (int i = 0; i < names.length; i++) {
            jdbc.sql("INSERT INTO common_mirror.vendor VALUES (?, ?, 900000001)")
                    .params(firstId + i, names[i])
                    .update();
        }
    }

    private List<Long> candidates(String sourceText) throws Exception {
        jdbc.sql(
                        "INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, status) VALUES (?, 'ERP_VENDOR_CODE', 'V77', ?, 'CANDIDATE')")
                .params(HandoffFixtures.TENANT, sourceText)
                .update();
        String body =
                mvc.perform(get("/api/v1/erp-code-mappings"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        return json.readTree(body)
                .path("data")
                .path(0)
                .path("candidates")
                .valueStream()
                .map(c -> c.path("vendorId").asLong())
                .toList();
    }

    @Test
    void u133ConfirmsVendorAndItemRejectsInvalidAndConflictingReconfirmAndHandlesConcurrency()
            throws Exception {
        UUID term1 = UUID.fromString("20000000-0000-4000-8000-000000000011");
        UUID term2 = UUID.fromString("20000000-0000-4000-8000-000000000012");
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.expression (term_id, source_id, expression_type, raw_text, context, definition)
                        VALUES (?, 900000001, 'item', '핀A', '{}'::jsonb, '정의A'),
                               (?, 900000001, 'item', '핀B', '{}'::jsonb, '정의B')\
                        """)
                .params(term1, term2)
                .update();

        UUID vendorMapId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, status)
                                VALUES (?, 'ERP_VENDOR_CODE', 'V88', '한결세라믹', 'CANDIDATE') RETURNING tenant_code_map_id\
                                """)
                        .params(HandoffFixtures.TENANT)
                        .query(UUID.class)
                        .single();
        UUID itemMapId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, status)
                                VALUES (?, 'ERP_ITEM_CODE', 'MAT-88', '핀A', 'NOT_FOUND') RETURNING tenant_code_map_id\
                                """)
                        .params(HandoffFixtures.TENANT)
                        .query(UUID.class)
                        .single();
        UUID releasedMapId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, status)
                                VALUES (?, 'ERP_VENDOR_CODE', 'V-REL', '해제', 'RELEASED') RETURNING tenant_code_map_id\
                                """)
                        .params(HandoffFixtures.TENANT)
                        .query(UUID.class)
                        .single();
        UUID deletedMapId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, status, deleted_at)
                                VALUES (?, 'ERP_VENDOR_CODE', 'V-DEL2', '삭제', 'CANDIDATE', now()) RETURNING tenant_code_map_id\
                                """)
                        .params(HandoffFixtures.TENANT)
                        .query(UUID.class)
                        .single();

        // 둘 다 넣거나 둘 다 비우거나 다른 종류면 422
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", vendorMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"vendorId\":1001,\"termId\":\"" + term1 + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", vendorMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"termId\":\"" + term1 + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 없는 업체 / 없는 표현 -> 422
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", vendorMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"vendorId\":999999}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", itemMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"termId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // RELEASED -> 422, deleted_at 있음 -> 404
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", releasedMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"vendorId\":1001}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", deletedMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"vendorId\":1001}"))
                .andExpect(status().isNotFound());

        // 거래처 확정(동시에 같은 값 + 다른 값 호출 -> 하나만 확정되고 다른 값은 422)
        List<CompletableFuture<String>> calls =
                List.of(
                        CompletableFuture.supplyAsync(() ->
                                confirmOrCode(
                                        vendorMapId, new CodeMappings.ConfirmRequest(1001L, null))),
                        CompletableFuture.supplyAsync(() ->
                                confirmOrCode(
                                        vendorMapId,
                                        new CodeMappings.ConfirmRequest(1014L, null))));
        List<String> outcomes = calls.stream().map(CompletableFuture::join).toList();
        assertThat(outcomes).containsExactlyInAnyOrder("OK", "VALIDATION_FAILED");

        Long confirmedVendor =
                jdbc.sql(
                                "SELECT vendor_id FROM venfit.tenant_code_map WHERE tenant_code_map_id = ?")
                        .param(vendorMapId)
                        .query(Long.class)
                        .single();
        Long otherVendor = confirmedVendor == 1001L ? 1014L : 1001L;

        // 같은 값으로 다시 확정 -> 처음 결과 반환
        String firstConfirm =
                mvc.perform(
                                post("/api/v1/erp-code-mappings/{id}/confirm", vendorMapId)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"vendorId\":" + confirmedVendor + "}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.status").value("CONFIRMED"))
                        .andExpect(jsonPath("$.data.confirmedBy").value("P20101"))
                        .andExpect(jsonPath("$.data.confirmedAt").isNotEmpty())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String secondConfirm =
                mvc.perform(
                                post("/api/v1/erp-code-mappings/{id}/confirm", vendorMapId)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"vendorId\":" + confirmedVendor + "}"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(json.readTree(secondConfirm).path("data").path("confirmedAt").asString())
                .isEqualTo(json.readTree(firstConfirm).path("data").path("confirmedAt").asString());

        // 다른 값으로 변경 시도 -> 422 VALIDATION_FAILED
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", vendorMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"vendorId\":" + otherVendor + "}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.details[0].field").value("vendorId"));

        // NOT_FOUND 상태 품목코드 확정 -> 200 CONFIRMED
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", itemMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"termId\":\"" + term1 + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.data.confirmedBy").value("P20101"));

        // 권한: REQUESTER 403
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post("/api/v1/erp-code-mappings/{id}/confirm", itemMapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"termId\":\"" + term1 + "\"}"))
                .andExpect(status().isForbidden());
    }

    private String confirmOrCode(UUID id, CodeMappings.ConfirmRequest req) {
        try {
            codeMappings.confirmForBuyer(id, req);
            return "OK";
        } catch (ApiException e) {
            return e.code().name();
        }
    }
}
