package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** U-053 */
class DraftEditTests extends RfqApiTest {

    @Test
    void changesOnlyGivenFieldsAndNeedsNewApproval() {
        Draft first = draft();
        jdbc.sql(
                        """
                        INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at)
                        SELECT tenant_id, draft_version_id, 'APPROVED', 'VALID', payload_hash, 'P20101', now() FROM venfit.draft_version\
                        """)
                .update();
        var edited = edit(first, first.hash(), Map.of("subject", "고친 제목"));
        assertThat(edited.status()).isEqualTo(200);
        assertThat(edited.data().path("versionNo").asInt()).isEqualTo(2);
        assertThat(count("approval WHERE effect_status = 'EXPIRED'")).isEqualTo(1);
        var view = view(first);
        assertThat(view.path("subject").asString()).isEqualTo("고친 제목");
        assertThat(view.path("body").asString()).isEqualTo(BODY);
        assertThat(view.path("to").get(0).asString()).isEqualTo("sales@v14.example");
        assertThat(view.path("payloadHash")).isEqualTo(edited.data().path("payloadHash"));
        assertThat(view.path("needsReapproval").asBoolean()).isTrue();
        assertThat(count("draft_version WHERE version_no = 2 AND edited_by = 'P20101'"))
                .isEqualTo(1);
        assertThat(edit(first, first.hash(), Map.of("subject", "늦은 수정")).code())
                .isEqualTo("VERSION_MISMATCH");

        // 따옴표가 있는 ETag도 받고, 내용이 같으면 판을 늘리지 않는다.
        String hash = view.path("payloadHash").asString();
        assertThat(edit(first, "\"" + hash + "\"", Map.of("subject", "고친 제목")).data())
                .isEqualTo(edited.data());
        assertThat(count("draft_version")).isEqualTo(2);
        assertThat(approve(first, key()).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(approve(new Draft(null, first.draftId(), 2, hash), key()).status())
                .isEqualTo(202);
    }

    @Test
    void recipientIsSavedForTheNextMailToo() {
        Draft draft = draft();
        for (var to :
                Arrays.asList(
                        List.of(),
                        List.of("a@x.example", "b@x.example"),
                        List.of("글자"),
                        List.of("a@x"),
                        List.of("이름 <a@x.example>"),
                        List.of("a@x.example,b@x.example"),
                        List.of("a@x.example\r\nBcc: b@x.example"),
                        List.of("buyer@mail.CORP.example"),
                        Arrays.asList((String) null))) {
            assertThat(edit(draft, draft.hash(), Map.of("to", to)).code())
                    .as("%s", to)
                    .isEqualTo("RECIPIENT_NOT_ALLOWED");
        }
        assertThat(value("SELECT recipient FROM venfit.rfq_vendor")).isEqualTo("sales@v14.example");
        assertThat(edit(draft, draft.hash(), Map.of("to", List.of("new@v14.example"))).status())
                .isEqualTo(200);
        assertThat(value("SELECT recipient FROM venfit.rfq_vendor")).isEqualTo("new@v14.example");
        assertThat(view(draft).path("recipientCheck").asString()).isEqualTo("EMAIL_NOT_MATCHED");
        draft(draft.rfqVendorId(), "다시 쓴 제목");
        assertThat(view(draft).path("to").get(0).asString()).isEqualTo("new@v14.example");
    }

    @Test
    void refusesInvalidSentOrClosedDrafts() {
        Draft draft = draft();
        for (Map<String, ?> body :
                List.of(
                        Map.of("subject", " "),
                        Map.of("subject", "제목\nBcc: x"),
                        Map.of("body", "\n"),
                        Map.of("body", "본\0문"),
                        Map.of("attachments", List.of(Map.of("name", "a.pdf"))))) {
            assertThat(edit(draft, draft.hash(), body).code())
                    .as("%s", body)
                    .isEqualTo("VALIDATION_FAILED");
        }
        assertThat(
                        call(patch("/api/v1/mail-drafts/" + draft.draftId())
                                        .contentType("application/json")
                                        .content("{}"))
                                .code())
                .isEqualTo("VALIDATION_FAILED");
        login("P99999", Role.BUYER);
        assertThat(edit(draft, draft.hash(), Map.of("subject", "남의 초안")).status()).isEqualTo(404);
        login("P20101", Role.REQUESTER);
        assertThat(edit(draft, draft.hash(), Map.of("subject", "권한 없음")).code())
                .isEqualTo("FORBIDDEN");
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(edit(draft, draft.hash(), Map.of("subject", "종료")).code())
                .isEqualTo("LINE_CLOSED");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = NULL").update();
        ADAPTER.send = "UNKNOWN";
        String execution = approve(draft, key()).data().path("executionId").asString();
        assertThat(edit(draft, draft.hash(), Map.of("subject", "발송 중")).code())
                .isEqualTo("ALREADY_SENT");
        reconcile(execution);
        assertThat(edit(draft, draft.hash(), Map.of("subject", "발송 끝")).code())
                .isEqualTo("ALREADY_SENT");
        assertThat(count("draft_version")).isEqualTo(1);
    }

    @Test
    void simultaneousEditsKeepOne() {
        Draft draft = draft();
        var codes =
                Stream.of("하나", "둘")
                        .map(s ->
                                CompletableFuture.supplyAsync(() ->
                                        edit(draft, draft.hash(), Map.of("subject", s)).status()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(codes).containsExactlyInAnyOrder(200, 409);
        assertThat(count("draft_version")).isEqualTo(2);
    }

    private Reply edit(Draft draft, String ifMatch, Object body) {
        return call(
                patch("/api/v1/mail-drafts/" + draft.draftId())
                        .header("If-Match", ifMatch)
                        .contentType("application/json")
                        .content(json.writeValueAsString(body)));
    }

    private JsonNode view(Draft draft) {
        return read("/api/v1/mail-drafts/" + draft.draftId()).data();
    }
}
