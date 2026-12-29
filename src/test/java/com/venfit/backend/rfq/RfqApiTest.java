package com.venfit.backend.rfq;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 견적요청 API 시험의 공통 준비. */
@IntegrationTest
@Sql("/seed/common-test.sql") // 합성 애너테이션 안의 @Sql은 하위 클래스가 물려받지 않는다
public abstract class RfqApiTest {

    protected static final String LINE = "10000000-0000-4000-8000-000000000011";
    protected static final String BODY = "안녕하세요. 견적을 요청드립니다.\n비밀본문";
    protected static final FakeAdapter ADAPTER = new FakeAdapter();

    @DynamicPropertySource
    protected static void adapter(DynamicPropertyRegistry registry) {
        registry.add("spring.http.serviceclient.erp.base-url", ADAPTER::url);
        registry.add("venfit.mail.internal-domains", () -> "venfit.example, corp.example");
        registry.add("venfit.files.dir", () -> "build/test-files");
    }

    /** 도구 API를 부르는 실행의 품목행. */
    protected String toolLine = LINE;

    @Autowired protected MockMvc mvc;
    @Autowired protected JdbcClient jdbc;
    @Autowired protected JsonMapper json;
    @Autowired protected RfqTargets targets;

    public record Reply(int status, JsonNode body, String etag) {

        public JsonNode data() {
            return body.path("data");
        }

        public String code() {
            return body.path("error").path("code").asString();
        }
    }

    @BeforeEach
    protected void resetAdapter() {
        ADAPTER.reset();
        login("P20101", Role.BUYER);
    }

    @AfterEach
    protected void restoreUser() {
        login("P20101", Role.BUYER);
    }

    protected static void login(String empNo, Role... roles) {
        TempCommon.user = new CurrentUser(empNo, Set.of(roles));
    }

    protected Reply call(MockHttpServletRequestBuilder request) {
        try {
            var response = mvc.perform(request).andReturn().getResponse();
            String body = response.getContentAsString(StandardCharsets.UTF_8);
            return new Reply(
                    response.getStatus(),
                    json.readTree(body.isEmpty() ? "{}" : body),
                    response.getHeader("ETag"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected Reply read(String path) {
        return call(line(path, get(path)));
    }

    protected Reply write(String path, String key, Object body) {
        var request =
                line(path, post(path))
                        .contentType("application/json")
                        .content(json.writeValueAsString(body));
        return call(key == null ? request : request.header("Idempotency-Key", key));
    }

    private MockHttpServletRequestBuilder line(String path, MockHttpServletRequestBuilder request) {
        return path.startsWith("/tools/") ? request.header("X-Pr-Line-Id", toolLine) : request;
    }

    protected static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    protected void select(long... vendorIds) {
        for (long id : vendorIds) {
            targets.select(UUID.fromString(LINE), id, null, "P20101");
        }
    }

    protected static Map<String, Object> rfqBody(Long... vendorIds) {
        return Map.of(
                "vendorIds",
                List.of(vendorIds),
                "replyDeadline",
                OffsetDateTime.now().plusDays(7).toString(),
                "conditions",
                Map.of("deliveryPlace", "파주 1공장", "paymentTerms", "월말 60일"));
    }

    /** 업체를 고르고 U-050까지 한다. 업체 순서대로 rfqVendorId를 돌려준다. */
    protected List<String> request(Long... vendorIds) {
        select(Stream.of(vendorIds).mapToLong(v -> v).toArray());
        return write("/api/v1/purchase-request-lines/" + LINE + "/rfqs", key(), rfqBody(vendorIds))
                .data()
                .path("rfqVendorIds")
                .valueStream()
                .map(JsonNode::asString)
                .toList();
    }

    public record Draft(String rfqVendorId, String draftId, int versionNo, String hash) {}

    /** T-14 */
    protected Draft draft(String rfqVendorId, String subject) {
        return draft(rfqVendorId, subject, BODY);
    }

    protected Draft draft(String rfqVendorId, String subject, String body) {
        var data =
                write(
                                "/tools/v1/mail-drafts",
                                null,
                                Map.of(
                                        "kind",
                                        "RFQ_MAIL",
                                        "rfqVendorId",
                                        rfqVendorId,
                                        "subject",
                                        subject,
                                        "body",
                                        body,
                                        "attachments",
                                        List.of()))
                        .data();
        return new Draft(
                rfqVendorId,
                data.path("draftId").asString(),
                data.path("versionNo").asInt(),
                data.path("payloadHash").asString());
    }

    /** 업체 하나로 초안까지 만든다. */
    protected Draft draft() {
        return draft(request(1014L).getFirst(), "견적 요청");
    }

    protected Reply approve(Draft draft, String key) {
        return write(
                "/api/v1/mail-drafts/" + draft.draftId() + "/approve",
                key,
                Map.of("versionNo", draft.versionNo(), "approvedPayloadHash", draft.hash()));
    }

    protected Reply reconcile(String executionId) {
        return write("/api/v1/mail-sends/" + executionId + "/reconcile", key(), Map.of());
    }

    /** 서버가 미리 만들어 두는 후속 메일의 빈 초안. 협상 메일은 승인된 목표를 따른다. */
    protected void prepare(String kind, String rfqVendorId) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no)
                        SELECT tenant_id, ?, rfq_vendor_id, 'WRITING', 0 FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?::uuid\
                        """)
                .params(kind, rfqVendorId)
                .update();
        if ("NEGOTIATION_MAIL".equals(kind)) {
            quote(rfqVendorId, 196000, 10);
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET status = 'NEGOTIATING' WHERE rfq_vendor_id = ?::uuid")
                    .param(rfqVendorId)
                    .update();
            jdbc.sql(
                            """
                            WITH d AS (INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no)
                                       SELECT tenant_id, 'NEGO_TARGET', rfq_vendor_id, 'DONE', 1 FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?::uuid RETURNING tenant_id, draft_id, rfq_vendor_id),
                            n AS (INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                                  SELECT tenant_id, draft_id, 1, '{"targetAmount": "196000.00"}', 'x' FROM d RETURNING tenant_id, draft_version_id),
                            a AS (INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at)
                                  SELECT tenant_id, draft_version_id, 'APPROVED', 'VALID', 'x', 'P20101', now() FROM n)
                            UPDATE venfit.draft m SET basis_draft_version_id = n.draft_version_id FROM n, d WHERE m.rfq_vendor_id = d.rfq_vendor_id AND m.kind = 'NEGOTIATION_MAIL'\
                            """)
                    .param(rfqVendorId)
                    .update();
        }
    }

    protected Reply tool(String kind, String rfqVendorId) {
        var body =
                new HashMap<String, Object>(
                        Map.of(
                                "kind",
                                kind,
                                "rfqVendorId",
                                rfqVendorId,
                                "subject",
                                "후속 안내",
                                "body",
                                BODY));
        if ("NEGOTIATION_MAIL".equals(kind)) {
            body.put(
                    "basisDraftVersionId",
                    jdbc.sql(
                                    "SELECT basis_draft_version_id::text FROM venfit.draft WHERE rfq_vendor_id = ?::uuid AND kind = ? ORDER BY created_at DESC LIMIT 1")
                            .params(rfqVendorId, kind)
                            .query(String.class)
                            .optional()
                            .orElse(null));
        }
        return write("/tools/v1/mail-drafts", null, body);
    }

    /** 업체의 새 유효 견적. 앞 견적은 옛 판이 된다. */
    protected void quote(String rfqVendorId, int finalAmount, int leadTimeDays) {
        UUID id = UUID.fromString(rfqVendorId);
        jdbc.sql(
                        "UPDATE venfit.quote SET is_latest = false, status = 'SUPERSEDED', updated_at = now() WHERE rfq_vendor_id = ?")
                .param(id)
                .update();
        UUID quote =
                jdbc.sql(
                                """
                                WITH m AS (
                                    INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id, received_at, process_status, reply_type)
                                    SELECT tenant_id, 'IN', 'test', gen_random_uuid()::text, rfq_vendor_id, ?, 'LINKED', 'QUOTE' FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?
                                    RETURNING tenant_id, mail_message_id, rfq_vendor_id)
                                INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status, vendor_quote_no, item_match, quoted_qty, uom, final_amount,
                                    unit_price, lead_time_days, lead_time_basis, payment_terms, source_locations, field_status, status, is_latest)
                                SELECT tenant_id, rfq_vendor_id, (SELECT count(*) + 1 FROM venfit.quote q WHERE q.rfq_vendor_id = m.rfq_vendor_id), 'ORIGINAL', mail_message_id, 'CONVERTED', 'Q-SECRET',
                                    '{"matched": true}', 2, 'EA', ?, ?, ?, 'CALENDAR_DAYS', '월말 60일', '{}', '{}', 'VALID', true FROM m RETURNING quote_id\
                                """)
                        .params(
                                OffsetDateTime.now(),
                                id,
                                finalAmount,
                                finalAmount / 2,
                                leadTimeDays)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        """
                        UPDATE venfit.rfq_vendor SET latest_quote_id = ?, last_reply_at = now(), status = CASE status WHEN 'NEGOTIATING' THEN status ELSE 'QUOTED' END WHERE rfq_vendor_id = ?\
                        """)
                .params(quote, id)
                .update();
    }

    /** 준비된 초안에 T-14로 글을 쓴다. */
    protected Draft followup(String kind, String rfqVendorId) {
        var data = tool(kind, rfqVendorId).data();
        return new Draft(
                rfqVendorId,
                data.path("draftId").asString(),
                data.path("versionNo").asInt(),
                data.path("payloadHash").asString());
    }

    /** 품목행의 업체 선정이 끝난 상태로 만든다. */
    protected void selectVendor() {
        jdbc.sql(
                        """
                        WITH m AS (
                            INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, process_status)
                            SELECT tenant_id, 'IN', 'selected', gen_random_uuid()::text, 'IGNORED' FROM venfit.purchase_request_line LIMIT 1 RETURNING mail_message_id),
                        q AS (
                            INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status, source_locations, field_status, status)
                            SELECT v.tenant_id, v.rfq_vendor_id, 99, 'ORIGINAL', m.mail_message_id, 'CONVERTED', '{}', '{}', 'REVIEWING' FROM venfit.rfq_vendor v, m LIMIT 1
                            RETURNING tenant_id, rfq_vendor_id, quote_id)
                        INSERT INTO venfit.quote_comparison (tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom, assumed_order_date, calendar_key, status,
                            selected_rfq_vendor_id, selected_quote_id, selection_reason, selected_by, selected_at)
                        SELECT tenant_id, ?::uuid, (SELECT count(*) + 1 FROM venfit.quote_comparison), 'FINAL_REVIEW', 2, 'EA', '2027-01-01', 'KR_DEFAULT:v1', 'CONFIRMED', rfq_vendor_id, quote_id, '최저가', 'P20101', now() FROM q\
                        """)
                .param(LINE)
                .update();
    }

    protected void hold(String kind) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind)
                        SELECT tenant_id, purchase_request_id, purchase_request_line_id, ?, 'USER' FROM venfit.purchase_request_line\
                        """)
                .param(kind)
                .update();
    }

    protected int count(String from) {
        return jdbc.sql("SELECT count(*) FROM venfit." + from).query(Integer.class).single();
    }

    protected String value(String sql) {
        return jdbc.sql(sql).query((rs, i) -> String.valueOf(rs.getString(1))).single();
    }
}
