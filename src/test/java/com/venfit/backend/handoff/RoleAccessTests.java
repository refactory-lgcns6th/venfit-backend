package com.venfit.backend.handoff;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/** 같은 고객사에서도 담당이 아니거나 역할이 맞지 않으면 어떤 API로도 자료를 보거나 바꾸거나 보내지 못한다. */
class RoleAccessTests extends TenantIsolationTests {

    /** U-002의 오류는 404뿐이다. 역할이 대화의 채널과 맞지 않으면 대화가 없는 것으로 답한다. */
    private static final String CHAT = "POST /api/v1/chat/sessions/{conversationId}/messages";

    /** T-23. 도구의 역할 확인은 ToolAccessTests가 보고, 여기서는 에이전트마다 자기 채널의 대화만 찾는지 본다. */
    private static final String SEARCH = "GET /tools/v1/sessions";

    /** U-116은 모든 역할이 본인 작업을 본다. 역할이 없어도 막지 않고, 남의 작업은 404다. */
    private static final String OPERATION = "GET /api/v1/operations/{operationId}";

    /** 명세의 호출 역할. 구매 담당자만 부르는 화면 API는 BUYER_ONLY에 둔다. */
    private static final Map<String, Set<Role>> ROLES =
            Map.ofEntries(
                    entry("POST /api/v1/chat/sessions", Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(CHAT, Set.of(Role.REQUESTER, Role.BUYER)),
                    entry("GET /api/v1/chat/sessions", Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(
                            "GET /api/v1/chat/sessions/{conversationId}",
                            Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(
                            "POST /api/v1/chat/sessions/{conversationId}/resume",
                            Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(
                            "POST /api/v1/chat/sessions/{conversationId}/scope-consent",
                            Set.of(Role.REQUESTER)),
                    entry(SEARCH, Set.of(Role.REQUESTER, Role.BUYER)),
                    entry("GET /api/v1/purchase-requests", Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(
                            "GET /api/v1/purchase-requests/{purchaseRequestId}",
                            Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(
                            "GET /api/v1/purchase-requests/{purchaseRequestId}/draft",
                            Set.of(Role.REQUESTER)),
                    entry(
                            "PATCH /api/v1/purchase-requests/{purchaseRequestId}/lines/{purchaseRequestLineId}",
                            Set.of(Role.REQUESTER)),
                    entry(
                            "DELETE /api/v1/purchase-requests/{purchaseRequestId}/lines/{purchaseRequestLineId}",
                            Set.of(Role.REQUESTER)),
                    entry(
                            "POST /api/v1/purchase-requests/{purchaseRequestId}/lines/{purchaseRequestLineId}/item-selection",
                            Set.of(Role.REQUESTER)),
                    entry(
                            "POST /api/v1/purchase-requests/{purchaseRequestId}/cancel",
                            Set.of(Role.REQUESTER)),
                    entry(
                            "POST /api/v1/purchase-requests/{purchaseRequestId}/submit",
                            Set.of(Role.REQUESTER)),
                    entry(
                            "GET /api/v1/purchase-requests/{purchaseRequestId}/submission",
                            Set.of(Role.REQUESTER)),
                    entry(
                            "GET /api/v1/purchase-requests/{purchaseRequestId}/audit-trail",
                            Set.of(Role.BUYER, Role.ADMIN, Role.OPERATOR)),
                    entry(
                            "GET /api/v1/purchase-requests/{purchaseRequestId}/usage",
                            Set.of(Role.BUYER, Role.ADMIN, Role.OPERATOR)),
                    entry(
                            "POST /api/v1/mail-sends/{executionId}/reconcile",
                            Set.of(Role.BUYER, Role.ADMIN, Role.OPERATOR)),
                    entry(
                            "POST /api/v1/erp-transfers/{draftId}/reconcile",
                            Set.of(Role.BUYER, Role.ADMIN, Role.OPERATOR)),
                    entry("GET /api/v1/executions", Set.of(Role.BUYER, Role.ADMIN, Role.OPERATOR)),
                    entry("GET /api/v1/data/mirror/status", Set.of(Role.values())),
                    entry(OPERATION, Set.of(Role.values())),
                    entry("GET /api/v1/admin/mirror/syncs", Set.of(Role.ADMIN, Role.OPERATOR)),
                    entry("POST /api/v1/admin/mirror/syncs", Set.of(Role.ADMIN, Role.OPERATOR)),
                    entry("GET /api/v1/admin/signal-permission", Set.of(Role.ADMIN)),
                    entry("POST /api/v1/admin/signal-permission", Set.of(Role.ADMIN)),
                    entry("GET /api/v1/ops/runs", Set.of(Role.ADMIN, Role.OPERATOR)),
                    entry("GET /api/v1/ops/runs/{taskRunId}", Set.of(Role.ADMIN, Role.OPERATOR)));

    /** 명세의 호출 역할이 구매 담당자뿐인 화면 API. */
    private static final Set<String> BUYER_ONLY =
            Set.of(
                    "GET /api/v1/approvals",
                    "GET /api/v1/briefing",
                    "GET /api/v1/comparisons/{quoteComparisonId}",
                    "POST /api/v1/comparisons/{quoteComparisonId}/fallback-review/acknowledge",
                    "POST /api/v1/draft-versions/{draftVersionId}/fallback-review/acknowledge",
                    "GET /api/v1/erp-code-mappings",
                    "POST /api/v1/erp-code-mappings/{tenantCodeMapId}/confirm",
                    "GET /api/v1/erp-transfers/{draftId}",
                    "PATCH /api/v1/erp-transfers/{draftId}",
                    "POST /api/v1/erp-transfers/{draftId}/approve",
                    "POST /api/v1/erp-transfers/{draftId}/receipts/{handoffReceiptId}/resolve",
                    "POST /api/v1/erp-transfers/{draftId}/revoke",
                    "POST /api/v1/eval-runs/{evalRunId}/fallback-review/acknowledge",
                    "GET /api/v1/final-reviews/{quoteComparisonId}",
                    "POST /api/v1/mail-approvals/{approvalId}/revoke",
                    "GET /api/v1/mail-drafts/{draftId}",
                    "PATCH /api/v1/mail-drafts/{draftId}",
                    "POST /api/v1/mail-drafts/{draftId}/approve",
                    "POST /api/v1/mail-drafts/{draftId}/legal-review",
                    "POST /api/v1/mail-drafts/{draftId}/legal-review/acknowledge",
                    "POST /api/v1/mail-drafts/{draftId}/reject",
                    "GET /api/v1/mail-sends/{executionId}",
                    "POST /api/v1/mail-sends/{executionId}/resolve",
                    "POST /api/v1/negotiation-targets/{draftVersionId}/approve",
                    "POST /api/v1/negotiation-targets/{draftVersionId}/drafts",
                    "GET /api/v1/notifications",
                    NOTIFICATION_STREAM,
                    "POST /api/v1/notifications/{notificationId}/read",
                    "POST /api/v1/purchase-request-lines/{lineId}/hold",
                    "POST /api/v1/purchase-request-lines/{lineId}/resume",
                    "GET /api/v1/purchase-request-lines/{purchaseRequestLineId}",
                    "GET /api/v1/purchase-request-lines/{purchaseRequestLineId}/comparisons",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/comparisons",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/erp-transfer-drafts",
                    "GET /api/v1/purchase-request-lines/{purchaseRequestLineId}/erp-transfer-targets",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/erp-transfers",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/evidence-requests",
                    "GET /api/v1/purchase-request-lines/{purchaseRequestLineId}/final-reviews",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/final-reviews",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/negotiation-targets",
                    "GET /api/v1/purchase-request-lines/{purchaseRequestLineId}/post-handoff-quotes",
                    "GET /api/v1/purchase-request-lines/{purchaseRequestLineId}/recommendation",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/recommendation/next-page",
                    "GET /api/v1/purchase-request-lines/{purchaseRequestLineId}/recommendation/vendors/{vendorId}",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/recommendation/rerun",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/reinquiries",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/rfq-target-choices",
                    "POST /api/v1/purchase-request-lines/{purchaseRequestLineId}/rfqs",
                    "GET /api/v1/purchase-request-lines/{purchaseRequestLineId}/vendors/{vendorId}/trade-history",
                    "POST /api/v1/purchase-requests/{requestId}/hold",
                    "POST /api/v1/purchase-requests/{requestId}/resume",
                    "GET /api/v1/quotes/{quoteId}",
                    "PATCH /api/v1/quotes/{quoteId}/fields",
                    "POST /api/v1/quotes/{quoteId}/late-decision",
                    "POST /api/v1/quotes/{quoteId}/rehandoff-decision",
                    "GET /api/v1/quotes/{quoteId}/source",
                    "PUT /api/v1/quotes/{quoteId}/source-selection",
                    "GET /api/v1/received-messages",
                    "GET /api/v1/received-messages/{mailMessageId}",
                    "GET /api/v1/received-messages/{mailMessageId}/attachments/{index}",
                    "POST /api/v1/received-messages/{mailMessageId}/candidate-exclusions",
                    "POST /api/v1/received-messages/{mailMessageId}/links",
                    "POST /api/v1/rfq-vendors/{rfqVendorId}/buyer-reply/complete",
                    "PUT /api/v1/rfq-vendors/{rfqVendorId}/latest-quote",
                    "POST /api/v1/rfq-vendors/{rfqVendorId}/negotiation-closure",
                    "GET /api/v1/rfq-vendors/{rfqVendorId}/negotiation-targets",
                    "POST /api/v1/rfq-vendors/{rfqVendorId}/negotiation-targets",
                    "GET /api/v1/rfqs/{rfqId}",
                    "POST /api/v1/rfqs/{rfqId}/deadline-decisions",
                    "POST /api/v1/rfqs/{rfqId}/notice-drafts",
                    "GET /api/v1/rfqs/{rfqId}/replies",
                    "GET /api/v1/vendors/{vendorId}");

    /** 담당이 따로 없어 다른 구매 담당자도 쓰는 API. 업체 상세(U-047)는 callWithIds가 이미 뺀다. */
    private static final Set<String> SHARED =
            Set.of(
                    // U-132·U-133: 거래처·품목 코드 대응은 구매요청이 아니라 고객사의 것이다
                    "GET /api/v1/erp-code-mappings",
                    "POST /api/v1/erp-code-mappings/{tenantCodeMapId}/confirm",
                    // T-08: 남의 ID가 아니라 사업자번호로 조회한다. 품목행은 ToolGuard가 본다
                    "GET /tools/v1/erp/suppliers/{businessRegNo}/transactions",
                    // T-09: 공통 업체의 근거. 품목행은 ToolGuard가 본다
                    "GET /tools/v1/vendors/{vendorId}/meta");

    private String empNo;
    private Set<Role> roles;

    @Override
    Set<String> shared() {
        return SHARED;
    }

    @Override
    String loginFor(boolean requester) {
        login(empNo, roles.toArray(Role[]::new));
        return requester && roles.contains(Role.REQUESTER) ? "requester" : "buyer";
    }

    @Test
    void otherEmployeesIdsAreNotFoundChangedOrSent() {
        otherEmployee();
        var before = rows();
        var replies = callWithIds();
        assertThat(replies)
                .hasSizeGreaterThan(60)
                .allSatisfy((api, reply) ->
                        assertThat(reply.status()).isEqualTo(adminOnly(api) ? 403 : 404));
        assertThat(rows()).isEqualTo(before);
        assertThat(ADAPTER.calls).isEmpty();
    }

    @Test
    void listsHideOtherEmployeesRows() {
        otherEmployee();
        var replies = callLists();
        assertThat(replies)
                .allSatisfy((api, reply) -> {
                    assertThat(reply.status()).isEqualTo(adminOnly(api) ? 403 : 200);
                    assertThat(reply.body().toString())
                            .doesNotContain(
                                    ids.values().stream().filter(id -> id.length() == 36).toList());
                });
        // 위의 T-23은 요청자 에이전트가 부른다. 구매 담당자 에이전트도 남의 대화를 찾지 못한다
        jdbc.sql("UPDATE venfit.conversation SET channel = 'BUYER'").update();
        roles = Set.of(Role.BUYER);
        var search = callApi(HttpMethod.GET, "/tools/v1/sessions");
        assertThat(search.status()).isEqualTo(200);
        assertThat(search.body().toString()).doesNotContain(ids.get("conversationId"));
    }

    /** 새 화면 API는 명세의 역할을 표에 적어야 통과한다. */
    @Test
    void everyScreenApiHasItsRoles() {
        var classified = new TreeSet<>(ROLES.keySet());
        classified.remove(SEARCH);
        assertThat(BUYER_ONLY).doesNotContainAnyElementsOf(classified);
        classified.addAll(BUYER_ONLY);
        assertThat(screenApis().keySet()).containsExactlyInAnyOrderElementsOf(classified);
    }

    /** 담당자나 요청자 본인이어도 역할이 하나도 없거나 맞지 않으면 거절한다. */
    @Test
    void wrongRoleIsForbidden() {
        ownConversation("P20101", "BUYER");
        var before = rows();
        var replies = new TreeMap<String, Reply>();
        screenApis()
                .forEach((api, method) -> {
                    roles = Set.of();
                    if (!api.equals(OPERATION)) {
                        replies.put(api + " 역할 없음", callAsOwner(api, method));
                    }
                    for (Role role : EnumSet.complementOf(EnumSet.copyOf(rolesOf(api)))) {
                        roles = Set.of(role);
                        replies.put(api + " " + role, callAsOwner(api, method));
                    }
                });
        ownConversation("P20101", "BUYER"); // callAsOwner가 역할에 맞춰 바꾼 것을 되돌린다
        assertThat(replies)
                .hasSizeGreaterThan(200)
                .allSatisfy((api, reply) -> {
                    boolean chat = api.startsWith(CHAT + " ");
                    assertThat(reply.status()).isEqualTo(chat ? 404 : 403);
                    assertThat(reply.code()).isEqualTo(chat ? "NOT_FOUND" : "FORBIDDEN");
                });
        assertThat(rows()).isEqualTo(before);
        assertThat(ADAPTER.calls).isEmpty();
    }

    @Test
    void employeeWithoutRolesCanReadOnlyTheirOwnOperation() {
        roles = Set.of();
        String path = OPERATION.substring("GET ".length());

        empNo = "P20101";
        var own = callApi(HttpMethod.GET, path);
        assertThat(own.status()).isEqualTo(200);
        assertThat(own.data().path("operationId").asString()).isEqualTo(ids.get("operationId"));

        empNo = "P20102";
        var other = callApi(HttpMethod.GET, path);
        assertThat(other.status()).isEqualTo(404);
        assertThat(other.code()).isEqualTo("NOT_FOUND");
    }

    /** U-001·U-002. 채널에 맞는 역할이 없으면 본인이어도 막는다. 반대 방향은 ChatTests가 본다. */
    @Test
    void roleMustMatchTheChannel() {
        ownConversation("M20101", "BUYER");
        var before = rows();

        empNo = "P20101";
        roles = Set.of(Role.BUYER);
        ids.put("channel", "REQUESTER");
        var opened = callApi(HttpMethod.POST, "/api/v1/chat/sessions");
        assertThat(opened.status()).isEqualTo(403);
        assertThat(opened.code()).isEqualTo("FORBIDDEN");

        empNo = "M20101";
        roles = Set.of(Role.REQUESTER);
        var sent = callApi(HttpMethod.POST, "/api/v1/chat/sessions/{conversationId}/messages");
        // 에이전트 주소가 비어 있어 에이전트를 부르면 503이다
        assertThat(sent.status()).isEqualTo(404);
        assertThat(sent.code()).isEqualTo("NOT_FOUND");

        assertThat(rows()).isEqualTo(before);
        assertThat(ADAPTER.calls).isEmpty();
    }

    /** U-003·U-004. 구매 담당자 역할을 잃고 요청자 역할만 남으면 본인의 예전 구매 담당자 대화도 보이지 않는다. */
    @Test
    void ownBuyerConversationIsHiddenFromRequesterRole() {
        ownConversation("M20101", "BUYER");
        empNo = "M20101";

        roles = Set.of(Role.BUYER);
        assertThat(callApi(HttpMethod.GET, "/api/v1/chat/sessions").body().toString())
                .contains(ids.get("conversationId"));
        assertThat(callApi(HttpMethod.GET, "/api/v1/chat/sessions/{conversationId}").status())
                .isEqualTo(200);

        roles = Set.of(Role.REQUESTER);
        var list = callApi(HttpMethod.GET, "/api/v1/chat/sessions");
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body().toString()).doesNotContain(ids.get("conversationId"));
        var detail = callApi(HttpMethod.GET, "/api/v1/chat/sessions/{conversationId}");
        assertThat(detail.status()).isEqualTo(404);
        assertThat(detail.code()).isEqualTo("NOT_FOUND");
    }

    /** 위 시험이 헛돌지 않는지 본다. 명세의 역할 하나만 있어도 본인은 같은 호출로 자료를 찾는다. */
    @Test
    void eachAllowedRoleFindsOwnRows() {
        var replies = new TreeMap<String, Reply>();
        var apis = screenApis();
        apis.put(SEARCH, HttpMethod.GET);
        apis.forEach((api, method) -> {
            for (Role role : rolesOf(api)) {
                reset();
                roles = Set.of(role);
                var reply =
                        callAsOwner(
                                api, api.equals(NOTIFICATION_STREAM) ? HttpMethod.HEAD : method);
                replies.put(api + " " + role, reply);
                // 목록은 비어도 200이라 본인 자료가 있는지도 본다
                assertThat(reply.body().toString())
                        .as(api + " " + role)
                        .contains(listed().getOrDefault(api, ""));
            }
        });
        assertThat(replies)
                .allSatisfy((api, reply) -> assertThat(reply.status()).isNotIn(403, 404, 500));
    }

    /** 자기 구매요청이 따로 있는 다른 구매 담당자이자 요청자. 도구는 자기 품목행의 실행으로 부른다. */
    private void otherEmployee() {
        empNo = "P20102";
        roles = Set.of(Role.REQUESTER, Role.BUYER);
        toolLine =
                value(
                        fill(
                                """
                                WITH c AS (
                                    INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status)
                                    SELECT tenant_id, 'P20102', channel, status FROM venfit.conversation WHERE conversation_id = '{conversationId}' RETURNING tenant_id, conversation_id),
                                p AS (
                                    INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key)
                                    SELECT tenant_id, conversation_id, 'P20102', 'P20102', 'REGISTERED', 'other' FROM c RETURNING tenant_id, purchase_request_id)
                                INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, item_name, line_status)
                                SELECT tenant_id, purchase_request_id, 1, '다른 품목', '다른 품목', 'REGISTERED' FROM p RETURNING purchase_request_line_id
                                """));
    }

    /** 요청자의 자료는 요청자가, 나머지는 담당자가 본인이다. 대화는 역할마다 따로 있어 역할에 맞춘다. */
    private Reply callAsOwner(String api, HttpMethod method) {
        boolean requester =
                roles.equals(Set.of(Role.REQUESTER)) && !api.equals(OPERATION)
                        || rolesOf(api).equals(Set.of(Role.REQUESTER));
        empNo = requester ? "M20101" : "P20101";
        ids.put("channel", requester ? "REQUESTER" : "BUYER");
        if (api.contains("/sessions")) {
            ownConversation(empNo, ids.get("channel"));
        }
        return callApi(method, api.substring(api.indexOf(' ') + 1));
    }

    private void ownConversation(String owner, String channel) {
        jdbc.sql(
                        "UPDATE venfit.conversation SET emp_no = ?, channel = ? WHERE conversation_id = ?::uuid")
                .params(owner, channel, ids.get("conversationId"))
                .update();
    }

    /** 도구 API와 역할이 필요 없는 API만 뺀다. 나머지는 모두 역할 표에 있어야 한다. */
    private Map<String, HttpMethod> screenApis() {
        var apis = apis();
        apis.keySet().removeIf(api -> api.contains(" /tools/") || NO_ROLE.contains(api));
        return apis;
    }

    private static Set<Role> rolesOf(String api) {
        return BUYER_ONLY.contains(api) ? Set.of(Role.BUYER) : ROLES.get(api);
    }

    /** 도구 API는 사람의 역할 표에 없고 관리자 전용도 없다. */
    private static boolean adminOnly(String api) {
        return !api.contains(" /tools/")
                && Collections.disjoint(rolesOf(api), Set.of(Role.REQUESTER, Role.BUYER));
    }
}
