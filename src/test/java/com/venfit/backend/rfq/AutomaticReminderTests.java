package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.common.ToolRun;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 자동 독촉 작업이 T-14로 쓸 수 있는 초안. */
class AutomaticReminderTests extends RfqApiTest {

    @Test
    void writesOnlyTheReminderOfItsOwnVendors() {
        select(1001, 1002);
        var vendors = request(1001L, 1002L);
        for (String vendor : vendors) {
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET status = 'REPLY_WAIT', sent_at = now() WHERE rfq_vendor_id = ?::uuid")
                    .param(vendor)
                    .update();
            prepare("REMINDER_MAIL", vendor);
        }
        UUID id =
                jdbc.sql(
                                """
                                INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, payload)
                                SELECT tenant_id, 'SCHEDULE', 'reminder-test', 'REMINDER_DRAFT', 'RUNNING', purchase_request_line_id, 'SYSTEM',
                                       jsonb_build_object('rfqVendorIds', jsonb_build_array(?::text))
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING task_run_id
                                """)
                        .params(vendors.get(0), LINE)
                        .query(UUID.class)
                        .single();
        var run = new ToolRun(id, "REMINDER_DRAFT", "SYSTEM");
        for (String kind :
                new String[] {"RFQ_MAIL", "REINQUIRY_MAIL", "NEGOTIATION_MAIL", "NOTICE_MAIL"}) {
            assertThat(draft(run, kind, vendors.get(0)).code())
                    .as(kind)
                    .isEqualTo("ACTION_NOT_ALLOWED");
        }
        assertThat(draft(run, "REMINDER_MAIL", vendors.get(1)).code())
                .isEqualTo("ACTION_NOT_ALLOWED");
        assertThat(count("draft_version")).isZero();

        assertThat(draft(run, "REMINDER_MAIL", vendors.get(0)).status()).isEqualTo(200);
        assertThat(count("draft_version")).isEqualTo(1);
    }

    private Reply draft(ToolRun run, String kind, String vendor) {
        return call(
                post("/tools/v1/mail-drafts")
                        .requestAttr(ToolRun.NAME, run)
                        .header("X-Pr-Line-Id", LINE)
                        .contentType("application/json")
                        .content(
                                json.writeValueAsString(
                                        Map.of(
                                                "kind",
                                                kind,
                                                "rfqVendorId",
                                                vendor,
                                                "subject",
                                                "독촉",
                                                "body",
                                                "회신 부탁드립니다."))));
    }
}
