package com.venfit.backend.handoff;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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

    /** 명세의 호출 역할. 여기 없는 화면 API는 모두 구매 담당자만 부른다. */
    private static final Map<String, Set<Role>> ROLES =
            Map.ofEntries(
                    entry("POST /api/v1/chat/sessions", Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(CHAT, Set.of(Role.REQUESTER, Role.BUYER)),
                    entry("GET /api/v1/chat/sessions", Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(
                            "GET /api/v1/chat/sessions/{conversationId}",
                            Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(SEARCH, Set.of(Role.REQUESTER, Role.BUYER)),
                    entry("GET /api/v1/purchase-requests", Set.of(Role.REQUESTER, Role.BUYER)),
                    entry(
                            "GET /api/v1/purchase-requests/{purchaseRequestId}",
                            Set.of(Role.REQUESTER, Role.BUYER)),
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

    /** 담당이 따로 없어 다른 구매 담당자도 쓰는 API. 업체 상세(U-047)는 callWithIds가 이미 뺀다. */
    private static final Set<String> SHARED =
            Set.of(
                    // U-132·U-133: 거래처·품목 코드 대응은 구매요청이 아니라 고객사의 것이다
                    "GET /api/v1/erp-code-mappings",
                    "POST /api/v1/erp-code-mappings/{tenantCodeMapId}/confirm",
                    // T-08: 남의 ID가 아니라 사업자번호로 조회한다. 품목행은 ToolGuard가 본다
                    "GET /tools/v1/erp/suppliers/{businessRegNo}/transactions");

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
        assertThat(replies)
                .hasSizeGreaterThan(200)
                .allSatisfy((api, reply) -> {
                    boolean chat = api.startsWith(CHAT);
                    assertThat(reply.status()).isEqualTo(chat ? 404 : 403);
                    assertThat(reply.code()).isEqualTo(chat ? "NOT_FOUND" : "FORBIDDEN");
                });
        assertThat(rows()).isEqualTo(before);
        assertThat(ADAPTER.calls).isEmpty();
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
                var reply = callAsOwner(api, method);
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
                        """
                        WITH c AS (
                            INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status)
                            SELECT tenant_id, 'P20102', channel, status FROM venfit.conversation RETURNING tenant_id, conversation_id),
                        p AS (
                            INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key)
                            SELECT tenant_id, conversation_id, 'P20102', 'P20102', 'REGISTERED', 'other' FROM c RETURNING tenant_id, purchase_request_id)
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, item_name, line_status)
                        SELECT tenant_id, purchase_request_id, 1, '다른 품목', '다른 품목', 'REGISTERED' FROM p RETURNING purchase_request_line_id
                        """);
    }

    /** 요청자의 자료는 요청자가, 나머지는 담당자가 본인이다. 대화는 역할마다 따로 있어 역할에 맞춘다. */
    private Reply callAsOwner(String api, HttpMethod method) {
        boolean requester =
                roles.equals(Set.of(Role.REQUESTER)) && !api.contains("/operations/")
                        || rolesOf(api).equals(Set.of(Role.REQUESTER));
        empNo = requester ? "M20101" : "P20101";
        ids.put("channel", requester ? "REQUESTER" : "BUYER");
        if (api.contains("/sessions")) {
            ownConversation(empNo, ids.get("channel"));
        }
        return callApi(method, api.substring(api.indexOf(' ') + 1));
    }

    private void ownConversation(String owner, String channel) {
        jdbc.sql("UPDATE venfit.conversation SET emp_no = ?, channel = ?")
                .params(owner, channel)
                .update();
    }

    /** 로그인과 내 정보는 역할과 상관없이 부른다. */
    private Map<String, HttpMethod> screenApis() {
        var apis = apis();
        apis.keySet()
                .removeIf(api ->
                        !api.contains(" /api/") || api.contains("/auth/") || api.endsWith("/me"));
        return apis;
    }

    private static Set<Role> rolesOf(String api) {
        return ROLES.getOrDefault(api, Set.of(Role.BUYER));
    }

    private static boolean adminOnly(String api) {
        return Collections.disjoint(rolesOf(api), Set.of(Role.REQUESTER, Role.BUYER));
    }
}
