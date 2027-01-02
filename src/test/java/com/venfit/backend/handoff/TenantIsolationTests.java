package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import com.venfit.backend.temp.TempCommon;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 다른 고객사의 ID로는 어떤 API도 자료를 보거나 바꾸거나 보내지 못한다. API 목록은 코드에서 읽어 새 API도 검사한다.
 *
 * <p>새 API에서 실패하면 고객사 조건을 확인하고, 본문이 필요하면 BODIES에, 새 ID는 seed에, 새 목록은 listed에 더한다.
 */
// .env의 실제 에이전트와 임베딩 모델을 쓰지 않는다
@TestPropertySource(properties = {"AGENT_API_URL=", "TERM_EMBEDDING_MODEL_ID="})
abstract class TenantIsolationTests extends RfqApiTest {

    private static final String UOM_PREVIEW =
            "/tools/v1/purchase-request-lines/{purchaseRequestLineId}/uom-conversion";

    /** ID를 받지 않는 쓰기. 여기 없는 쓰기는 모두 다른 고객사의 ID로 부른다. */
    private static final Set<String> NO_ID =
            Set.of(
                    "POST /api/v1/chat/sessions",
                    "POST /api/v1/admin/mirror/syncs",
                    "POST /api/v1/admin/signal-permission",
                    "POST /api/v1/auth/logout",
                    "POST /tools/v1/legal/search", // 모든 고객사가 함께 쓰는 조문
                    "POST /tools/v1/terms/resolve", // 모든 고객사가 함께 쓰는 표현
                    "POST /tools/v1/graph/query", // 고객사 자료가 없는 스펙 그래프
                    "POST /tools/v1/web/search", // 공개 웹
                    "POST /tools/v1/web/fetch"); // 공개 웹 페이지

    static final String NOTIFICATION_STREAM = "GET /api/v1/notifications/stream";

    /** U-143·U-145·U-119. 역할과 상관없이 부르고 남의 자료가 없다. */
    static final Set<String> NO_ROLE =
            Set.of("GET /api/v1/auth/login", "POST /api/v1/auth/logout", "GET /api/v1/me");

    /** 시험에 없는 ERP와 에이전트, 임베딩 모델이 필요한 곳까지 가서 503이 나는 API. 다른 API의 503은 실패다. */
    private static final Set<String> NEEDS_SERVER =
            Set.of(
                    "POST /api/v1/chat/sessions/{conversationId}/messages",
                    "POST /api/v1/erp-transfers/{draftId}/receipts/{handoffReceiptId}/resolve",
                    "POST /tools/v1/purchase-request-lines/{purchaseRequestLineId}/erp-transfer-drafts",
                    "POST /tools/v1/vendors/candidates");

    /** T-13. 진행 중인 평가와 그 평가를 맡은 추천 실행으로 부른다. */
    private static final String SAVE_EVALUATION =
            "/tools/v1/eval-runs/{evalRunId}/vendors/{vendorId}";

    private static final String SAVE_OBSERVATION = "/tools/v1/vendors/{vendorId}/observations";

    /** 본문 검사에서 먼저 끝나지 않게 하는 본문. {이름}은 심은 자료의 ID다. */
    private static final Map<String, String> BODIES = new HashMap<>();

    static {
        BODIES.put("/api/v1/chat/sessions", "{'channel':'{channel}'}");
        BODIES.put("/api/v1/admin/signal-permission", "{'status':'WITHDRAWN'}");
        String line = "/api/v1/purchase-request-lines/{purchaseRequestLineId}";
        String toolLine = "/tools/v1/purchase-request-lines/{purchaseRequestLineId}";
        String version = "{'versionNo':1,'payloadHash':'h','approvedPayloadHash':'h'";
        String resolved =
                "{'resolution':'CONFIRMED_NOT_SENT','documentClosed':true,'evidenceNote':'담당자가 확인한 근거입니다'}";
        BODIES.put(
                "/api/v1/chat/sessions/{conversationId}/messages",
                "{'clientMessageId':'{key}','text':'안녕'}");
        BODIES.put(
                "/api/v1/chat/sessions/{conversationId}/scope-consent",
                "{'turnId':'{turnId}','consent':'AGREED'}");
        BODIES.put(
                "/api/v1/purchase-requests/{purchaseRequestId}/submit", "{'confirmedVersionNo':1}");
        for (String action : List.of("hold", "resume")) {
            BODIES.put("/api/v1/purchase-request-lines/{lineId}/" + action, "{'reason':'시험'}");
            BODIES.put("/api/v1/purchase-requests/{requestId}/" + action, "{'reason':'시험'}");
        }
        BODIES.put(UOM_PREVIEW, "{'itemCode':'MAT-100110'}");
        BODIES.put(line + "/erp-transfer-drafts", "{'rfqVendorIds':['{rfqVendorId}']}");
        BODIES.put(
                line + "/erp-transfers",
                "{'quoteComparisonId':'{finalReviewId}','rfqVendorId':'{rfqVendorId}','selectionReason':'시험','draftId':'{transferId}','versionNo':1,'approvedPayloadHash':'h'}");
        BODIES.put(line + "/evidence-requests", "{'targets':[]}");
        BODIES.put("/api/v1/erp-transfers/{draftId}", "{'excluded':[]}");
        BODIES.put("/api/v1/erp-transfers/{draftId}/approve", version + "}");
        BODIES.put("/api/v1/erp-transfers/{draftId}/revoke", "{'reason':'시험'}");
        BODIES.put(
                "/api/v1/erp-transfers/{draftId}/receipts/{handoffReceiptId}/resolve",
                "{'resolution':'CONFIRMED_NOT_RECEIVED','evidenceNote':'담당자가 확인한 근거입니다'}");
        BODIES.put("/api/v1/erp-code-mappings/{tenantCodeMapId}/confirm", "{'vendorId':1014}");
        BODIES.put(
                line + "/reinquiries",
                "{'rfqVendorId':'{rfqVendorId}','missingFields':['deliveryDate']}");
        BODIES.put(
                line + "/negotiation-targets",
                "{'rfqVendorIds':['{rfqVendorId}'],'quoteComparisonId':'{quoteComparisonId}'}");
        BODIES.put(
                "/api/v1/rfq-vendors/{rfqVendorId}/negotiation-targets",
                "{'baseDraftVersionId':'{targetVersionId}','targetAmount':190000}");
        BODIES.put("/api/v1/mail-drafts/{draftId}/legal-review", version + "}");
        BODIES.put("/api/v1/mail-drafts/{draftId}/legal-review/acknowledge", version + "}");
        BODIES.put("/api/v1/rfq-vendors/{rfqVendorId}/negotiation-closure", "{'endReason':'시험'}");
        BODIES.put(
                "/api/v1/draft-versions/{draftVersionId}/fallback-review/acknowledge",
                version + "}");
        BODIES.put(
                "/tools/v1/rfq-vendors/{rfqVendorId}/negotiation-target-range",
                "{'quoteComparisonId':'{quoteComparisonId}'}");
        BODIES.put(
                "/tools/v1/rfq-vendors/{rfqVendorId}/negotiation-targets",
                "{'quoteComparisonId':'{quoteComparisonId}','targetAmount':190000,'basis':[]}");
        BODIES.put(
                "/tools/v1/mail-drafts/{draftId}/legal-reviews",
                version + ",'reviewRating':'OK','reasonText':'시험'}");
        BODIES.put(
                SAVE_EVALUATION,
                "{'status':'RECOMMENDABLE','erpTradingStatus':'TRADABLE','rank':1,'reason':'시험','reasonEvidenceIds':['900000001'],'specMatch':'VERIFIED','itemMatch':{'matchedSpecCount':1,'totalSpecCount':1,'matches':[]},'judgments':[]}");
        BODIES.put(
                SAVE_OBSERVATION,
                "{'evalRunId':'{openEvalRunId}','callNo':1,'metaCode':'revenue','result':'UNRESOLVED','unresolvedReason':'NO_RESULT'}");
        BODIES.put("/api/v1/quotes/{quoteId}/source-selection", "{'rawDocId':'{rawDocId}'}");
        BODIES.put(
                "/api/v1/quotes/{quoteId}/fields",
                "{'fields':[{'name':'paymentTerms','status':'MISMATCH','evidence':'시험'}]}");
        BODIES.put(
                "/api/v1/quotes/{quoteId}/late-decision", "{'decision':'DECLINED','reason':'시험'}");
        BODIES.put(
                "/api/v1/quotes/{quoteId}/rehandoff-decision", "{'decision':'KEEP','reason':'시험'}");
        BODIES.put(
                "/api/v1/rfq-vendors/{rfqVendorId}/latest-quote",
                "{'quoteId':'{quoteId}','reason':'시험'}");
        BODIES.put(line + "/final-reviews", "{'basisQuoteComparisonId':'{quoteComparisonId}'}");
        BODIES.put(
                toolLine + "/final-reviews",
                "{'basisQuoteComparisonId':'{quoteComparisonId}','explanations':[]}");
        BODIES.put(
                line + "/recommendation/next-page",
                "{'evalRunId':'10000000-0000-4000-8000-000000000021'}");
        BODIES.put(
                line + "/recommendation/rerun", "{'conditions':[{'text':'시험','isRequired':true}]}");
        BODIES.put(
                line + "/rfq-target-choices",
                "{'vendorId':1014,'action':'SELECTED','evalCandidateId':'10000000-0000-4000-8000-000000000031'}");
        BODIES.put(
                line + "/rfqs",
                "{'vendorIds':[1014],'replyDeadline':'2099-01-01T00:00:00Z','conditions':{'deliveryPlace':'파주','paymentTerms':'월말'}}");
        BODIES.put(
                "/api/v1/rfqs/{rfqId}/deadline-decisions",
                "{'action':'EXTEND','rfqVendorIds':['{rfqVendorId}'],'newDeadlineAt':'2099-01-01T00:00:00Z','reason':'시험'}");
        BODIES.put(
                "/api/v1/rfqs/{rfqId}/notice-drafts",
                "{'rfqVendorIds':['{rfqVendorId}'],'reason':'시험'}");
        BODIES.put("/api/v1/mail-drafts/{draftId}", "{'subject':'새 제목','body':'새 본문'}");
        BODIES.put("/api/v1/mail-drafts/{draftId}/approve", version + "}");
        BODIES.put("/api/v1/mail-drafts/{draftId}/reject", "{'reason':'시험'}");
        BODIES.put("/api/v1/mail-approvals/{approvalId}/revoke", "{'reason':'시험'}");
        BODIES.put("/api/v1/mail-sends/{executionId}/resolve", resolved);
        BODIES.put(
                "/api/v1/received-messages/{mailMessageId}/links",
                "{'rfqVendorIds':['{rfqVendorId}'],'replyType':'QUOTE'}");
        BODIES.put(
                "/api/v1/received-messages/{mailMessageId}/candidate-exclusions",
                "{'rfqVendorId':'{rfqVendorId}','reason':'시험'}");
        BODIES.put(
                "/tools/v1/metadata/collect",
                "{'purchaseRequestLineId':'{purchaseRequestLineId}','targets':[{'vendorId':1014,'metaCodes':['product_spec']}],'triggerKind':'AUTO'}");
        BODIES.put(
                "/tools/v1/vendors/candidates",
                "{'purchaseRequestLineId':'{purchaseRequestLineId}','specs':{'category':[],'specList':[]},'terms':[{'text':'시험','embedding':[]}],'embeddingModelId':'m'}");
        BODIES.put(
                "/tools/v1/mail-drafts",
                "{'kind':'RFQ_MAIL','rfqVendorId':'{rfqVendorId}','subject':'제목','body':'본문'}");
        BODIES.put(
                "/tools/v1/purchase-requests/{purchaseRequestId}/draft",
                "{'versionNo':1,'lines':[{'lineNo':1,'rawText':'시험','missingFields':[]}]}");
    }

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @Autowired DataSource db;

    final Map<String, String> ids = new HashMap<>();

    @BeforeEach
    void seed() {
        login("P20101", Role.values());
        var s = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        ids.putAll(
                Map.of(
                        "purchaseRequestId", HandoffFixtures.PR.toString(),
                        "purchaseRequestLineId", LINE,
                        "conversationId", "10000000-0000-4000-8000-0000000000f1",
                        "evalRunId", "10000000-0000-4000-8000-000000000021",
                        "rfqId", s.rfqId().toString(),
                        "rfqVendorId", s.rv14().toString(),
                        "quoteId", s.q14().toString(),
                        "quoteComparisonId", s.comparisonId().toString(),
                        "finalReviewId", s.finalReviewId().toString()));
        ids.putAll(Map.of("vendorId", "1014", "businessRegNo", "0000001014", "index", "0"));
        ids.put("lineId", ids.get("purchaseRequestLineId"));
        ids.put("requestId", ids.get("purchaseRequestId"));
        String mail = waitingDraft("RFQ_MAIL", "rfq_vendor_id", "rfqVendorId");
        ids.put("mailDraftId", mail);
        ids.put("waitingDraftId", waitingDraft("NOTICE_MAIL", "rfq_vendor_id", "rfqVendorId"));
        ids.put("draftVersionId", versionOf(mail));
        ids.put(
                "targetVersionId",
                versionOf(waitingDraft("NEGO_TARGET", "rfq_vendor_id", "rfqVendorId")));
        ids.put(
                "transferId",
                waitingDraft("ERP_TRANSFER", "purchase_request_line_id", "purchaseRequestLineId"));
        approve(versionOf(ids.get("transferId")));
        ids.put("approvalId", approve(ids.get("draftVersionId")));
        ids.put(
                "executionId",
                insert(
                        "execution (tenant_id, action, target_type, target_id, request_key, payload_hash, approval_id, status, started_at, actor)",
                        "'MAIL_SEND', 'DRAFT_VERSION', '{draftVersionId}', 'k', 'h', '{approvalId}', 'UNKNOWN', now(), 'P20101'"));
        ids.put("operationId", ids.get("executionId"));
        ids.put(
                "handoffReceiptId",
                insert(
                        "handoff_receipt (tenant_id, draft_version_id, rfq_vendor_id, quote_id, execution_id, status)",
                        "'"
                                + versionOf(ids.get("transferId"))
                                + "', '{rfqVendorId}', '{quoteId}', '{executionId}', 'UNKNOWN'"));
        try {
            Files.createDirectories(Path.of("build/test-files"));
            Files.writeString(Path.of("build/test-files/isolation"), "{}");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ids.put(
                "rawDocId",
                insert(
                        "raw_doc (tenant_id, document_key, storage_ref, captured_at)",
                        "'isolation', 'isolation', now()"));
        String files =
                fill(
                        "[{\"name\": \"견적.pdf\", \"rawDocId\": \"{rawDocId}\", \"scanStatus\": \"ALLOWED\", \"allowed\": true}]");
        jdbc.sql(
                        "WITH q AS (UPDATE venfit.quote SET raw_doc_id = ?::uuid RETURNING mail_message_id) UPDATE venfit.mail_message SET attachments = ?::jsonb WHERE mail_message_id IN (SELECT mail_message_id FROM q)")
                .params(ids.get("rawDocId"), files)
                .update();
        ids.put(
                "linkedMailId",
                value(
                        "SELECT mail_message_id FROM venfit.quote WHERE quote_id = '"
                                + s.q14()
                                + "'"));
        ids.put(
                "mailMessageId",
                insert(
                        "mail_message (tenant_id, direction, mailbox_id, message_id, sender, subject, received_at, process_status, raw_doc_id, candidate_bindings, attachments)",
                        """
                        'IN', 'IC', 'link-wait', 's@test', 'RE', now(), 'LINK_WAIT', '{rawDocId}', '[{"rfqId": "{rfqId}", "rfqVendorId": "{rfqVendorId}", "clue": "SENDER"}]', '\
                        """
                                + files
                                + "'"));
        ids.put(
                "tenantCodeMapId",
                insert(
                        "tenant_code_map (tenant_id, map_kind, source_key, source_text, status)",
                        "'ERP_VENDOR_CODE', 'V99', '새 거래처', 'CANDIDATE'"));
        ids.put(
                "notificationId",
                insert(
                        "notification (tenant_id, recipient_emp_no, kind, purchase_request_id, message, status)",
                        "'P20101', 'REPLY_STATUS', '{purchaseRequestId}', '시험', 'SENT'"));
        // 설정은 ID가 없어 결정한 사람으로 알아본다
        ids.put("consentBy", "10000000-0000-4000-8000-0000000000f9");
        jdbc.sql(
                        """
                        INSERT INTO venfit.app_config (config_key, tenant_id, value, updated_by)
                        VALUES ('signal/consent', ?::uuid, jsonb_build_object('status', 'APPROVED', 'decided_by', ?::text, 'decided_at', '2026-12-29T00:00:00Z'), 'A00001'),
                               ('mirror/applied/aurora', ?::uuid, '{"bundle_version": 1, "applied_at": "2026-12-29T00:00:00Z"}', 'A00001')
                        ON CONFLICT (config_key) DO UPDATE SET tenant_id = excluded.tenant_id, value = excluded.value
                        """)
                .params(HandoffFixtures.TENANT, ids.get("consentBy"), HandoffFixtures.TENANT)
                .update();
        ids.put(
                "taskRunId",
                insert(
                        "task_run (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor)",
                        "'USER_ACTION', 'e', 'RFQ_DRAFT', 'RUNNING', '{purchaseRequestLineId}', 'P20101'"));
        // 다른 API가 최신 평가로 보지 않게 끝난 평가보다 먼저 만든 것으로 둔다
        ids.put(
                "openEvalRunId",
                insert(
                        "eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria, created_at)",
                        "'{purchaseRequestLineId}', 'PR_REGISTERED', 'open', 'RANKING', '[]', now() - interval '1 day'"));
        ids.put(
                "recommendRunId",
                insert(
                        "task_run (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, payload)",
                        "'ERP_EVENT', 'recommend', 'VENDOR_RECOMMEND', 'RUNNING', '{purchaseRequestLineId}', 'SYSTEM', '{\"evalRunId\": \"{openEvalRunId}\"}'"));
        insert(
                "collection_call (tenant_id, purchase_request_line_id, eval_run_id, request_id, request_body, call_no, calls_remaining)",
                "'{purchaseRequestLineId}', '{openEvalRunId}', gen_random_uuid(), '{}', 1, 2");
        insert(
                "eval_collect_item (tenant_id, eval_run_id, vendor_id, meta_code, trigger, call_no, status)",
                "'{openEvalRunId}', {vendorId}, 'revenue', 'AUTO', 1, 'UPDATING'");
        ids.put(
                "chatMessageId",
                insert(
                        "chat_message (tenant_id, conversation_id, turn_id, role, content)",
                        "'{conversationId}', gen_random_uuid(), 'USER', '시험'"));
        ids.put(
                "turnId",
                value(
                        fill(
                                "SELECT turn_id FROM venfit.chat_message WHERE chat_message_id = '{chatMessageId}'")));
        jdbc.sql(
                        fill(
                                "UPDATE venfit.task_run SET purchase_request_id = '{purchaseRequestId}', mail_message_id = '{mailMessageId}', chat_message_id = '{chatMessageId}' WHERE task_run_id = '{taskRunId}'"))
                .update();
        // 동의(U-015)는 답변에 저장된 이벤트와 실행에 연결된 초안으로 찾는다
        insert(
                "chat_message (tenant_id, conversation_id, turn_id, role, content, ui_payload)",
                """
                '{conversationId}', '{turnId}', 'ASSISTANT', '시험', jsonb_build_array(jsonb_build_object('type', 'scope.consent.required',
                  'data', '{"includedLines":[{"rawText":"시험"}],"excludedServices":["시험"]}'))\
                """);
        insert(
                "task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, actor)",
                "'CHAT_TURN', '{turnId}', 'CHAT', 'DONE', '{purchaseRequestId}', 'M20101'");
        String buyerConversation =
                insert(
                        "conversation (tenant_id, emp_no, channel, purchase_request_line_id, session_key, status)",
                        "'P20101', 'BUYER', '{purchaseRequestLineId}', 'status-tool-test', 'OPEN'");
        String buyerMessage =
                insert(
                        "chat_message (tenant_id, conversation_id, turn_id, role, content)",
                        "'" + buyerConversation + "', gen_random_uuid(), 'USER', '상태 조회'");
        ids.put(
                "buyerChatRunId",
                insert(
                        "task_run (tenant_id, start_kind, event_id, task, status, chat_message_id, actor)",
                        "'CHAT_TURN', 'status', 'CHAT', 'RUNNING', '"
                                + buyerMessage
                                + "', 'P20101'"));
    }

    private String waitingDraft(String kind, String column, String id) {
        String draft =
                insert(
                        "draft (tenant_id, kind, " + column + ", status, current_version_no)",
                        "'" + kind + "', '{" + id + "}', 'APPROVAL_WAIT', 1");
        insert(
                "draft_version (tenant_id, draft_id, version_no, content, payload_hash)",
                "'"
                        + draft
                        + "', 1, '{\"to\": [\"sales@v14.example\"], \"subject\": \"제목\", \"body\": \"본문\", \"attachments\": [], \"targetAmount\": \"190000.00\", \"included\": [], \"excluded\": []}', 'h'");
        return draft;
    }

    private String approve(String version) {
        return insert(
                "approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at)",
                "'" + version + "', 'APPROVED', 'VALID', 'h', 'P20101', now()");
    }

    private String versionOf(String draft) {
        return value(
                "SELECT draft_version_id FROM venfit.draft_version WHERE draft_id = '"
                        + draft
                        + "'");
    }

    private String insert(String into, String values) {
        String table = into.substring(0, into.indexOf(' '));
        return value(
                "INSERT INTO venfit."
                        + into
                        + " VALUES ('"
                        + HandoffFixtures.TENANT
                        + "', "
                        + fill(values)
                        + ") RETURNING "
                        + table
                        + "_id");
    }

    String fill(String text) {
        for (var id : ids.entrySet()) {
            text = text.replace("{" + id.getKey() + "}", id.getValue());
        }
        return text;
    }

    /** 이름이 같아도 주소에 따라 다른 자료를 가리킨다. */
    private String path(String api) {
        String draft = api.contains("/erp-transfers/") ? "{transferId}" : "{mailDraftId}";
        String path = api.replace("{draftId}", draft);
        if (api.contains("/negotiation-targets/{draftVersionId}")) {
            path = path.replace("{draftVersionId}", "{targetVersionId}");
        }
        if (api.contains("/final-reviews/{quoteComparisonId}")) {
            path = path.replace("{quoteComparisonId}", "{finalReviewId}");
        }
        if (api.equals(SAVE_EVALUATION)) {
            path = path.replace("{evalRunId}", "{openEvalRunId}");
        }
        if (api.endsWith("/classify")) {
            path = path.replace("{mailMessageId}", "{linkedMailId}");
        }
        path = fill(path);
        assertThat(path).as("seed에 없는 ID: " + api).doesNotContain("{");
        return path;
    }

    /** API를 부를 직원으로 로그인하고, 도구를 부를 에이전트를 돌려준다. */
    String loginFor(boolean requester) {
        login(requester ? "M20101" : "P20101", Role.values());
        return requester ? "requester" : "buyer";
    }

    Reply callApi(HttpMethod method, String api) {
        return callApi(method, api, "", UnaryOperator.identity());
    }

    Reply callApi(HttpMethod method, String api, String query, UnaryOperator<String> body) {
        // 요청자의 API는 요청자 본인의 것만 준다
        boolean uomPreview = api.equals(UOM_PREVIEW);
        boolean requester =
                uomPreview
                        || api.contains("/chat/")
                        || api.equals("/tools/v1/sessions")
                        || api.endsWith("/draft")
                        || api.contains("/purchase-requests/{purchaseRequestId}/lines/")
                        || api.endsWith("/cancel")
                        || api.endsWith("/submit")
                        || api.endsWith("/submission");
        String runKey =
                api.equals("/tools/v1/purchase-requests/{purchaseRequestId}/status")
                        ? "buyerChatRunId"
                        : "taskRunId";
        String agent = loginFor(requester);
        String key = key();
        ToolRun run =
                api.equals(SAVE_EVALUATION) || api.equals(SAVE_OBSERVATION)
                        ? new ToolRun(
                                UUID.fromString(ids.get("recommendRunId")),
                                "VENDOR_RECOMMEND",
                                "SYSTEM")
                        : new ToolRun(
                                UUID.fromString(ids.get(runKey)), "CHAT", TempCommon.user.empNo());
        return call(
                MockMvcRequestBuilders.request(method, path(api) + query)
                        .header("Idempotency-Key", key)
                        .header("If-Match", api.endsWith("/draft") ? "1" : "h")
                        .header("X-Pr-Id", ids.get("purchaseRequestId"))
                        .header("X-Pr-Line-Id", toolLine)
                        .header("X-Agent-Id", uomPreview ? "intake" : agent)
                        .requestAttr(ToolRun.NAME, run)
                        .contentType("application/json")
                        .content(
                                body.apply(
                                        fill(
                                                BODIES.getOrDefault(api, "{}")
                                                        .replace('\'', '"')
                                                        .replace("{key}", key)))));
    }

    Reply requesterStatus(String query) {
        return call(
                MockMvcRequestBuilders.get(
                                "/tools/v1/purchase-requests/"
                                        + ids.get("purchaseRequestId")
                                        + "/status"
                                        + query)
                        .header("X-Pr-Id", ids.get("purchaseRequestId"))
                        .header("X-Agent-Id", "requester")
                        .requestAttr(
                                ToolRun.NAME,
                                new ToolRun(
                                        UUID.fromString(ids.get("taskRunId")), "CHAT", "M20101")));
    }

    /**
     * 주소나 본문으로 ID를 받는 API. 업체 상세(U-047)는 공통 업체라 404가 아니어서 따로 본다. 실행 도구(T-24·T-33·T-34)는 도구를 열기 전에
     * 막혀 ToolAccessTests가 본다.
     */
    Map<String, Reply> callWithIds() {
        var replies = new TreeMap<String, Reply>();
        apis().forEach((api, method) -> {
            String path = api.substring(api.indexOf(' ') + 1);
            if ((path.contains("{") || method != HttpMethod.GET && !NO_ID.contains(api))
                    && !path.equals("/api/v1/vendors/{vendorId}")
                    && !path.equals("/tools/v1/specs/{specType}/schema")
                    && !api.equals("POST /tools/v1/runs/{taskRunId}/finish")
                    && !api.equals("GET /tools/v1/runs/{taskRunId}/budget")
                    && !api.equals("POST /tools/v1/runs/{taskRunId}/usage")
                    && !shared().contains(api)) {
                prepare();
                replies.put(api, callApi(method, path));
            }
        });
        return replies;
    }

    /** 남의 것이 없어 부르지 않을 API. */
    Set<String> shared() {
        return Set.of();
    }

    /** API마다 부르기 전에 할 일. */
    void prepare() {}

    /** 앞 API가 바꾼 자료를 되돌린다. */
    void reset() {
        new ResourceDatabasePopulator(new ClassPathResource("seed/common-test.sql")).execute(db);
        seed();
    }

    /** ID를 받지 않는 조회. */
    Map<String, Reply> callLists() {
        var replies = new TreeMap<String, Reply>();
        apis().forEach((api, method) -> {
            if (method == HttpMethod.GET
                    && !api.contains("{")
                    && !NO_ROLE.contains(api)
                    && !shared().contains(api)
                    && !api.equals(NOTIFICATION_STREAM)) { // 끝나지 않는 응답이라 LoginTests가 본다
                replies.put(api, callApi(method, api.substring(4)));
            }
        });
        return replies;
    }

    Map<String, HttpMethod> apis() {
        var apis = new TreeMap<String, HttpMethod>();
        mappings.getHandlerMethods()
                .forEach((info, handler) -> {
                    if (handler.getBeanType().getName().startsWith("com.venfit.")) {
                        var methods = info.getMethodsCondition().getMethods();
                        assertThat(methods)
                                .as("%s에 HTTP 메서드를 명시해야 함. 비어 있으면 이 목록에서 빠짐", info)
                                .isNotEmpty();
                        for (var method : methods) {
                            for (String path : info.getPatternValues()) {
                                apis.put(method + " " + path, method.asHttpMethod());
                            }
                        }
                    }
                });
        return apis;
    }

    /** 표마다 모든 행의 해시. */
    Map<String, String> rows() {
        var rows = new TreeMap<String, String>();
        for (String table :
                jdbc.sql("SELECT tablename FROM pg_tables WHERE schemaname = 'venfit'")
                        .query(String.class)
                        .list()) {
            rows.put(
                    table,
                    value(
                            "SELECT md5(string_agg(t::text, '' ORDER BY t::text)) FROM venfit."
                                    + table
                                    + " t"));
        }
        return rows;
    }

    /** 목록에서 자료를 알아보는 값. */
    Map<String, String> listed() {
        return Map.ofEntries(
                Map.entry("GET /api/v1/admin/signal-permission", ids.get("consentBy")),
                Map.entry("GET /api/v1/approvals", ids.get("waitingDraftId")),
                Map.entry("GET /api/v1/briefing", ids.get("purchaseRequestId")),
                Map.entry("GET /api/v1/chat/sessions", ids.get("conversationId")),
                Map.entry("GET /api/v1/erp-code-mappings", ids.get("tenantCodeMapId")),
                Map.entry("GET /api/v1/executions", ids.get("executionId")),
                Map.entry("GET /api/v1/notifications", ids.get("notificationId")),
                Map.entry("GET /api/v1/ops/runs", ids.get("taskRunId")),
                Map.entry("GET /api/v1/purchase-requests", ids.get("purchaseRequestId")),
                Map.entry("GET /api/v1/received-messages", ids.get("mailMessageId")),
                Map.entry("GET /tools/v1/briefing", ids.get("purchaseRequestId")),
                Map.entry("GET /tools/v1/sessions", ids.get("conversationId")));
    }

    @TestPropertySource(properties = "venfit.tenant-id=00000000-0000-4000-8000-0000000000c2")
    static class OtherTenantTests extends TenantIsolationTests {

        @Test
        void otherTenantsRowsAreNotFoundChangedOrSent() {
            var before = rows();
            var replies = callWithIds();
            // T-28은 품목행 확인을 ToolGuard(ToolAccessTests가 봄)에 맡겨, 여기서는 빈 결과가 온다
            var recommendation =
                    replies.remove(
                            "GET /tools/v1/purchase-request-lines/{purchaseRequestLineId}/recommendation");
            assertThat(recommendation.data().path("runs").isEmpty()).isTrue();
            assertThat(replies)
                    .hasSizeGreaterThan(60)
                    .allSatisfy((api, reply) -> assertThat(reply.status()).isEqualTo(404));
            assertThat(rows()).isEqualTo(before);
            assertThat(ADAPTER.calls).isEmpty();
        }

        /** U-116은 외부 실행과 AI 작업의 ID를 모두 받는다. */
        @Test
        void operationHidesBothKindsOfOtherTenant() {
            assertThat(read("/api/v1/operations/" + ids.get("executionId")).status())
                    .isEqualTo(404);
            assertThat(read("/api/v1/operations/" + ids.get("taskRunId")).status()).isEqualTo(404);
        }

        /** T-05는 요청자용·담당자용 두 메서드가 같은 주소를 쓴다. 담당자용은 callWithIds가 보고, 요청자용은 여기서 본다. */
        @Test
        void statusToolHidesOtherTenantForRequester() {
            assertThat(requesterStatus("").status()).isEqualTo(404);
            assertThat(requesterStatus("?erpPrNo=0010001046").status()).isEqualTo(404);
        }

        /** 업체는 공통 자료지만 거래처 코드는 고객사의 것이다. */
        @Test
        void vendorHidesOtherTenantsCode() {
            var vendor = read("/api/v1/vendors/1014");
            assertThat(vendor.status()).isEqualTo(200);
            assertThat(vendor.data().has("erpVendorCode")).isFalse();
        }

        @Test
        void listsHideOtherTenantsRows() {
            assertThat(callLists())
                    .allSatisfy((api, reply) -> {
                        assertThat(reply.status()).isEqualTo(200);
                        assertThat(reply.body().toString())
                                .doesNotContain(
                                        ids.values().stream()
                                                .filter(id -> id.length() == 36)
                                                .toList());
                    });
        }
    }

    /** 위 시험이 헛돌지 않는지 본다. 같은 고객사에서는 같은 호출이 자료를 찾는다. */
    static class SameTenantTests extends TenantIsolationTests {

        @Override
        void prepare() {
            reset();
        }

        @Test
        void sameCallsFindOwnRows() {
            var replies = callWithIds();
            assertThat(replies)
                    .allSatisfy((api, reply) -> assertThat(reply.status()).isNotIn(404, 500));
            assertThat(replies.keySet())
                    .filteredOn(api -> replies.get(api).status() == 503)
                    .containsExactlyInAnyOrderElementsOf(NEEDS_SERVER);
            assertThat(replies.get("PUT " + SAVE_EVALUATION).status()).isEqualTo(200);
            assertThat(replies.get("POST " + SAVE_OBSERVATION).status()).isEqualTo(200);
        }

        @Test
        void operationShowsBothKindsOfOwnRows() {
            assertThat(read("/api/v1/operations/" + ids.get("executionId")).status())
                    .isEqualTo(200);
            assertThat(read("/api/v1/operations/" + ids.get("taskRunId")).status()).isEqualTo(200);
        }

        @Test
        void statusToolShowsOwnRowForRequester() {
            assertThat(requesterStatus("").status()).isEqualTo(200);
            assertThat(requesterStatus("?erpPrNo=0010001046").status()).isEqualTo(200);
        }

        @Test
        void listsShowOwnRows() {
            assertThat(read("/api/v1/vendors/1014").data().path("erpVendorCode").asString())
                    .isEqualTo("V14");
            var lists = callLists();
            // 동기화 상태는 MirrorControllerTests가, 고객사 ERP를 읽는 품목 조회(T-02)는 ToolAccessTests가 본다.
            // 새 목록은 listed에 더해야 한다
            assertThat(lists.keySet())
                    .filteredOn(api -> !api.contains("/mirror/") && !api.endsWith("/erp/items"))
                    .containsExactlyInAnyOrderElementsOf(listed().keySet());
            assertThat(listed())
                    .allSatisfy(
                            (api, id) -> assertThat(lists.get(api).body().toString()).contains(id));
        }
    }

    /** 주소는 내 품목행으로 두고 본문이나 쿼리의 ID만 다른 고객사의 것으로 바꾼다. 주소에서 먼저 막히지 않아 그 ID를 직접 확인하는지 볼 수 있다. */
    static class ForeignInputTests extends TenantIsolationTests {

        /** 고객사 구분 없이 함께 쓰는 자료(품목 표현, 법령 조문)의 ID. */
        private static final Set<String> SHARED = Set.of("termId", "legalChunkId");

        /** BODIES에 없거나 다른 종류의 메일이라 따로 적는 본문. "주소 이름"으로 찾는다. */
        private static final Map<String, String> INPUT_BODIES =
                Map.of(
                        "/api/v1/erp-transfers/{draftId} rfqVendorId",
                        "{'excluded':[{'rfqVendorId':'{rfqVendorId}','reason':'시험'}]}",
                        "/tools/v1/mail-drafts basisDraftVersionId",
                        "{'kind':'NEGOTIATION_MAIL','rfqVendorId':'{rfqVendorId}','basisDraftVersionId':'{targetVersionId}','subject':'제목','body':'본문'}",
                        "/tools/v1/purchase-request-lines/{purchaseRequestLineId}/final-reviews rfqVendorId",
                        "{'basisQuoteComparisonId':'{quoteComparisonId}','explanations':[{'rfqVendorId':'{rfqVendorId}','text':'시험','evidenceIds':[]}]}",
                        "/tools/v1/quotes/{quoteId}/extract mailMessageId",
                        "{'mailMessageId':'{linkedMailId}'}",
                        "/tools/v1/quotes/{quoteId}/extract rawDocId",
                        "{'rawDocId':'{rawDocId}'}",
                        "/tools/v1/runs/{taskRunId}/usage llmUsageId",
                        "{'status':'PASS','llmUsageId':'10000000-0000-4000-8000-0000000000e1'}",
                        "/tools/v1/purchase-requests/{purchaseRequestId}/draft purchaseRequestLineId",
                        "{'versionNo':1,'lines':[{'purchaseRequestLineId':'{purchaseRequestLineId}','lineNo':1,'rawText':'시험','missingFields':[]}]}");

        /** ID를 확인하는 곳까지 가도록 자료의 상태를 맞추는 SQL. */
        private static final Map<String, List<String>> STATES =
                Map.of(
                        "/tools/v1/runs/{taskRunId}/usage llmUsageId",
                        List.of(
                                "INSERT INTO venfit.llm_usage (llm_usage_id, tenant_id, task_run_id, purchase_request_id, judgment_name, agent, model_id, model_tier, model_policy_version, region, prompt_version, input_hash, estimated_cost_usd, status) SELECT '10000000-0000-4000-8000-0000000000e1', tenant_id, task_run_id, purchase_request_id, 'mail_draft', 'quotation', 'm', 'MID', 1, 'r', '1', 'h', 0.1, 'STARTED' FROM venfit.task_run WHERE task_run_id = '{taskRunId}'"),
                        "/api/v1/erp-transfers/{draftId} rfqVendorId",
                        List.of("UPDATE venfit.handoff_receipt SET status = 'FAILED'"),
                        "/tools/v1/rfq-vendors/{rfqVendorId}/negotiation-targets quoteComparisonId",
                        List.of(
                                "UPDATE venfit.rfq_vendor SET status = 'NEGOTIATING' WHERE rfq_vendor_id = '{rfqVendorId}'"),
                        "/api/v1/purchase-request-lines/{purchaseRequestLineId}/erp-transfer-drafts rfqVendorIds",
                        List.of(
                                "UPDATE venfit.quote_comparison SET status = 'CONFIRMED', selected_rfq_vendor_id = '{rfqVendorId}', selected_quote_id = '{quoteId}', selection_reason = '시험', selected_by = 'P20101', selected_at = now() WHERE quote_comparison_id = '{finalReviewId}'",
                                "UPDATE venfit.draft SET status = 'DONE' WHERE draft_id = '{transferId}'"),
                        "/api/v1/rfqs/{rfqId}/notice-drafts rfqVendorIds",
                        List.of(
                                "UPDATE venfit.purchase_request SET deleted_at = now()",
                                "UPDATE venfit.rfq_vendor SET sent_at = now()"),
                        "/tools/v1/purchase-requests/{purchaseRequestId}/draft purchaseRequestLineId",
                        List.of("UPDATE venfit.purchase_request SET status = 'DRAFTING'"),
                        "/tools/v1/mail-drafts basisDraftVersionId",
                        List.of(
                                "INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no, basis_draft_version_id) SELECT tenant_id, 'NEGOTIATION_MAIL', rfq_vendor_id, 'WRITING', 0, '{targetVersionId}' FROM venfit.rfq_vendor WHERE rfq_vendor_id = '{rfqVendorId}'"),
                        "/tools/v1/rfqs/{rfqId}/replies rfqVendorId",
                        List.of(
                                "UPDATE venfit.mail_message SET raw_doc_id = '{rawDocId}' WHERE mail_message_id = '{linkedMailId}'",
                                "INSERT INTO venfit.mail_message_link (tenant_id, mail_message_id, rfq_vendor_id, linked_by) SELECT tenant_id, '{linkedMailId}', rfq_vendor_id, 'SYSTEM' FROM venfit.rfq_vendor WHERE rfq_vendor_id = '{rfqVendorId}'"));

        @Test
        void otherTenantsIdInTheBodyIsRefused() {
            var inputs = inputs(RequestBody.class);
            assertThat(inputs).hasSizeGreaterThan(15);
            assertThat(inputs)
                    .allSatisfy((input, method) -> {
                        String api = input.substring(0, input.indexOf(' '));
                        var id =
                                Pattern.compile(
                                        "(\""
                                                + input.substring(api.length() + 1)
                                                + "\":\\[?\")([0-9a-f-]{36})\"");
                        UnaryOperator<String> mine =
                                body ->
                                        INPUT_BODIES.containsKey(input)
                                                ? fill(INPUT_BODIES.get(input).replace('\'', '"'))
                                                : body;
                        prepare(input);
                        var before = rows();
                        var foreign =
                                callApi(
                                        method,
                                        api,
                                        "",
                                        body -> {
                                            var found = id.matcher(mine.apply(body));
                                            assertThat(found.find()).as("BODIES에 없는 ID").isTrue();
                                            return found.replaceFirst(
                                                    m -> m.group(1) + foreign(m.group(2)) + "\"");
                                        });
                        assertThat(foreign.status()).isIn(403, 404, 409, 422);
                        assertThat(rows()).isEqualTo(before);
                        // 내 품목행의 자료를 ERP에서 먼저 읽는 API가 있다
                        assertThat(ADAPTER.calls).allMatch(c -> "GET".equals(c.method()));
                        prepare(input);
                        var own = callApi(method, api, "", mine);
                        assertThat(own.status() + own.code())
                                .as("내 ID를 넣어도 같은 결과")
                                .isNotEqualTo(foreign.status() + foreign.code());
                    });
        }

        @Test
        void otherTenantsIdInTheQueryFindsNothing() {
            var inputs = inputs(RequestParam.class);
            assertThat(inputs).hasSizeGreaterThan(8);
            prepare("/tools/v1/rfqs/{rfqId}/replies rfqVendorId");
            assertThat(inputs)
                    .allSatisfy((input, method) -> {
                        String api = input.substring(0, input.indexOf(' '));
                        String name = input.substring(api.length() + 1);
                        String id = ids.get("targetId".equals(name) ? "draftVersionId" : name);
                        assertThat(id).as("seed에 없는 ID").isNotNull();
                        var own =
                                callApi(
                                        method,
                                        api,
                                        "?" + name + "=" + id,
                                        UnaryOperator.identity());
                        var foreign =
                                callApi(
                                        method,
                                        api,
                                        "?" + name + "=" + foreign(id),
                                        UnaryOperator.identity());
                        assertThat(own.status()).isEqualTo(200);
                        assertThat(foreign.status()).isIn(200, 404);
                        assertThat(foreign.body().toString())
                                .doesNotContain(
                                        ids.values().stream()
                                                .map(this::foreign)
                                                .filter(f -> !ids.containsValue(f))
                                                .toList());
                        assertThat(own.data()).as("내 ID를 넣어도 같은 결과").isNotEqualTo(foreign.data());
                    });
        }

        /** 내 자료를 심고, 그 전체를 ID만 바꿔 다른 고객사의 자료로 복제한다. */
        private void prepare(String input) {
            new ResourceDatabasePopulator(new ClassPathResource("seed/common-test.sql"))
                    .execute(db);
            seed();
            STATES.getOrDefault(input, List.of()).forEach(sql -> jdbc.sql(fill(sql)).update());
            resetAdapter();
            String copy =
                    jdbc
                            .sql(
                                    "SELECT table_name FROM information_schema.columns WHERE table_schema = 'venfit' AND column_name = 'tenant_id'")
                            .query(String.class)
                            .list()
                            .stream()
                            .map(
                                    """
                                    INSERT INTO venfit.%1$s OVERRIDING SYSTEM VALUE
                                    SELECT (jsonb_populate_record(NULL::venfit.%1$s, regexp_replace(to_jsonb(t)::text, '(-[0-9a-f]{4}-)4([0-9a-f]{3}-[89ab])', '\\15\\2', 'g')::jsonb)).*
                                    FROM venfit.%1$s t ON CONFLICT DO NOTHING;
                                    """
                                            ::formatted)
                            .collect(Collectors.joining());
            // 표의 순서와 관계없이 넣으려고 참조 확인을 잠시 끈다. 한 번에 보낸 SQL은 한 트랜잭션이라 끝나면 되돌아간다
            new JdbcTemplate(db).execute("SET LOCAL session_replication_role = replica;" + copy);
            assertThat(
                            jdbc.sql(
                                            "SELECT count(*) FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?::uuid")
                                    .param(foreign(ids.get("rfqVendorId")))
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(1);
        }

        /** 복제할 때 UUID의 판 번호 4를 5로 바꾼 것과 같은 ID. */
        private String foreign(String id) {
            return id.replaceFirst("(-[0-9a-f]{4}-)4([0-9a-f]{3}-[89ab])", "$15$2");
        }

        /** "주소 이름"으로 적은, 본문이나 쿼리로 받는 ID. 다음 쪽의 위치(cursor)는 자료를 가리키지 않아 뺀다. */
        private Map<String, HttpMethod> inputs(Class<? extends Annotation> source) {
            var inputs = new TreeMap<String, HttpMethod>();
            mappings.getHandlerMethods()
                    .forEach((info, handler) -> {
                        if (!handler.getBeanType().getName().startsWith("com.venfit.")) {
                            return;
                        }
                        for (var parameter : handler.getMethodParameters()) {
                            if (parameter.hasParameterAnnotation(source)) {
                                parameter.initParameterNameDiscovery(
                                        new DefaultParameterNameDiscoverer());
                                for (String name :
                                        idNames(
                                                parameter.getParameterName(),
                                                ResolvableType.forMethodParameter(parameter))) {
                                    for (String path : info.getPatternValues()) {
                                        info.getMethodsCondition()
                                                .getMethods()
                                                .forEach(m ->
                                                        inputs.put(
                                                                path + " " + name,
                                                                m.asHttpMethod()));
                                    }
                                }
                            }
                        }
                    });
            inputs.keySet()
                    .removeIf(i -> {
                        String name = i.substring(i.indexOf(' ') + 1);
                        return "cursor".equals(name) || SHARED.contains(name);
                    });
            return inputs;
        }

        private static List<String> idNames(String name, ResolvableType type) {
            Class<?> raw = type.toClass();
            if (raw == UUID.class) {
                return List.of(name);
            }
            if (List.class.isAssignableFrom(raw)) {
                return idNames(name, type.getGeneric(0));
            }
            return !raw.isRecord()
                    ? List.of()
                    : Stream.of(raw.getRecordComponents())
                            .flatMap(c ->
                                    idNames(
                                            c.getName(),
                                            ResolvableType.forMethodReturnType(c.getAccessor()))
                                            .stream())
                            .toList();
        }
    }
}
