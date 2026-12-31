package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.InboxMail;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** 회신 수집(RFQ-04, OPS-02). 메일 저장과 커서 전진은 한 트랜잭션이다. */
@Service
public class ReplyCollector {

    private static final Logger log = LoggerFactory.getLogger(ReplyCollector.class);
    private static final String SYSTEM = "SYSTEM";
    private static final String NO_SUCH_REQUEST = "0".repeat(32);

    /** 업체 v가 후보인, 아직 연결하지 않은 회신이 있는지 보는 SQL 조건. 담당자가 후보에서 제외하면 풀린다. */
    public static final String UNLINKED =
            " "
                    + """
                    EXISTS (SELECT 1 FROM venfit.mail_message u CROSS JOIN LATERAL jsonb_array_elements(u.candidate_bindings) b
                            WHERE u.tenant_id = v.tenant_id AND u.direction = 'IN' AND u.process_status = 'LINK_WAIT'
                              AND b ->> 'rfqVendorId' = CAST(v.rfq_vendor_id AS text))\
                    """
                    + " ";

    /** 보낸 사람 주소가 업체 v의 지금 주소이거나 메일을 보낸 적이 있는 주소인지 보는 SQL 조건. */
    private static final String FROM_VENDOR =
            " "
                    + """
                    (lower(v.recipient) = lower(:sender) OR EXISTS (
                            SELECT 1 FROM venfit.execution e JOIN venfit.draft_version n ON n.draft_version_id = e.target_id JOIN venfit.draft d ON d.draft_id = n.draft_id
                            CROSS JOIN LATERAL jsonb_array_elements_text(n.content -> 'to') a(address)
                            WHERE e.action = 'MAIL_SEND' AND e.status IN ('STARTED', 'UNKNOWN', 'SUCCEEDED') AND d.rfq_vendor_id = v.rfq_vendor_id
                              AND lower(a.address) = lower(:sender)))\
                    """
                    + " ";

    private final RfqLines lines;
    private final AttachmentStore files;
    private final WorkRecords records;
    private final Access access;
    private final ErpClient erp;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransactionTemplate tx;
    private final String mailboxId;

    ReplyCollector(
            RfqLines lines,
            AttachmentStore files,
            WorkRecords records,
            Access access,
            ErpClient erp,
            JdbcClient jdbc,
            JsonMapper json,
            TransactionTemplate tx,
            @Value("${venfit.mail.mailbox-id:purchase}") String mailboxId) {
        this.lines = lines;
        this.files = files;
        this.records = records;
        this.access = access;
        this.erp = erp;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = tx;
        this.mailboxId = mailboxId;
    }

    /** 온 메일을 끝까지 받았으면 true. 실패하면 그 앞까지만 전진하고 다음 주기에 이어서 받는다. 오류 내용에는 메일이 섞일 수 있어 종류만 남긴다. */
    boolean collect() {
        try {
            String token = access.erpReadToken();
            while (!receiveAll(token)) {
                // 다른 수집이 앞섰다. 옮겨진 자리부터 다시 받는다.
            }
            checked();
            return true;
        } catch (RuntimeException e) {
            log.warn("회신 수집을 멈췄습니다. 다음 주기에 이어서 받습니다. ({})", e.getClass().getSimpleName());
            return false;
        }
    }

    private boolean receiveAll(String token) {
        String cursor = cursor();
        Instant checkedAt = Instant.now();
        var inbox = erp.inbox(token, mailboxId, cursor).data();
        for (InboxMail mail : inbox.messages()) {
            if (!receive(token, mail, cursor)) {
                return false;
            }
            cursor = mail.messageId();
        }
        advance(cursor, inbox.nextCursor() == null ? cursor : inbox.nextCursor(), checkedAt);
        return true;
    }

    private record Checked(
            UUID rfqVendorId, UUID purchaseRequestLineId, String status, String next) {}

    /** 회신을 확인한 결과로 업체 상태를 맞춘다(RFQ-06, E-06). 확인하지 못해 멈춘 업체는 회신 대기로 돌리고, 기한이 지났으면 무응답으로 바꾼다. */
    private void checked() {
        for (Checked vendor : changed(null)) {
            tx.executeWithoutResult(t -> {
                lockMailbox();
                var line = lines.lock(vendor.purchaseRequestLineId());
                if (line.closed() || line.held()) {
                    return;
                }
                changed(vendor.rfqVendorId())
                        .forEach(now -> {
                            boolean updated =
                                    changeStatus(
                                            now.rfqVendorId(),
                                            now.purchaseRequestLineId(),
                                            now.status(),
                                            now.next());
                            if (updated && "NO_REPLY".equals(now.next())) {
                                closeReminders(now.rfqVendorId());
                                notifyNoReply(now.rfqVendorId());
                            }
                        });
            });
        }
    }

    /**
     * 상태를 바꿔야 하는 업체. 이 업체의 것일 수 있는 회신이 있으면 기한 전에도 확인 대기이고, 없으면서 기한 뒤에 온 메일을 모두 받았을 때만 무응답이다.
     * rfqVendorId가 있으면 그 업체만 본다.
     */
    private List<Checked> changed(UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT * FROM (
                            SELECT v.rfq_vendor_id, r.purchase_request_line_id, v.status,
                                   CASE WHEN\
                        """
                                + UNLINKED
                                + """
                                                     OR EXISTS (SELECT 1 FROM venfit.mail_message_link k JOIN venfit.mail_message m ON m.mail_message_id = k.mail_message_id
                                                                WHERE k.rfq_vendor_id = v.rfq_vendor_id AND m.reply_type IS NULL) THEN 'REPLY_CHECK_WAIT'
                                                WHEN v.reply_deadline >= COALESCE((SELECT CAST(c.value ->> 'checkedAt' AS timestamptz) FROM venfit.app_config c WHERE c.config_key = :config),
                                                                           '-infinity') THEN 'REPLY_WAIT'
                                                ELSE 'NO_REPLY' END AS next
                                    FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                    WHERE v.tenant_id = :tenant AND (CAST(:id AS uuid) IS NULL OR v.rfq_vendor_id = :id) AND r.status = 'OPEN'
                                      AND v.status IN ('REPLY_WAIT', 'REPLY_CHECK_WAIT') AND v.reply_deadline IS NOT NULL) x
                                WHERE status <> next\
                                """)
                .param("config", cursorKey())
                .param("tenant", access.tenantId())
                .param("id", rfqVendorId)
                .query(Checked.class)
                .list();
    }

    /** 그사이 다른 상태가 됐으면 두고, 바꿨을 때만 기록한다. */
    boolean changeStatus(UUID rfqVendorId, UUID lineId, String from, String to) {
        return Boolean.TRUE.equals(
                tx.execute(t -> {
                    lines.lock(lineId);
                    boolean updated =
                            jdbc.sql(
                                                    "UPDATE venfit.rfq_vendor SET status = ?, updated_at = now() WHERE rfq_vendor_id = ? AND status = ?")
                                            .params(to, rfqVendorId, from)
                                            .update()
                                    == 1;
                    if (updated) {
                        records.vendorStatus(
                                "SYSTEM", SYSTEM, lineId, rfqVendorId, from, to, Map.of());
                    }
                    return updated;
                }));
    }

    private void notifyNoReply(UUID rfqVendorId) {
        // 품목행 잠금 안에서 담당자가 바뀌었어도 같은 기한의 알림은 한 건만 만든다.
        jdbc.sql(
                        """
                        INSERT INTO venfit.notification (tenant_id, recipient_emp_no, kind, purchase_request_id, target_ref, message, status, event_id)
                        SELECT p.tenant_id, p.buyer_emp_no, 'REPLY_STATUS', p.purchase_request_id,
                               jsonb_build_object('purchaseRequestLineIds', jsonb_build_array(l.purchase_request_line_id)),
                               '회신 기한까지 답이 없는 업체가 있습니다.', 'PENDING', e.event_id
                        FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                        JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                        CROSS JOIN LATERAL (SELECT 'REPLY_STATUS/' || r.rfq_id || '/' || EXTRACT(EPOCH FROM v.reply_deadline) AS event_id) e
                        WHERE v.rfq_vendor_id = ? AND p.buyer_emp_no IS NOT NULL
                          AND NOT EXISTS (SELECT 1 FROM venfit.notification n
                                          WHERE n.tenant_id = p.tenant_id AND n.event_id = e.event_id AND n.kind = 'REPLY_STATUS')
                        ON CONFLICT DO NOTHING\
                        """)
                .param(rfqVendorId)
                .update();
    }

    private String cursorKey() {
        return "mailbox_cursor/" + mailboxId;
    }

    private String cursor() {
        jdbc.sql(
                        "INSERT INTO venfit.app_config (config_key, tenant_id, value) VALUES (?, ?, '{\"cursor\": null}') ON CONFLICT DO NOTHING")
                .params(cursorKey(), access.tenantId())
                .update();
        return jdbc.sql("SELECT value ->> 'cursor' FROM venfit.app_config WHERE config_key = ?")
                .param(cursorKey())
                .query((rs, i) -> new String[] {rs.getString(1)})
                .single()[0];
    }

    /**
     * 읽었던 자리일 때만 옮긴다. 오래 걸린 수집이 다른 수집이 옮긴 커서를 되돌리지 않는다. checkedAt은 그때까지 온 메일을 모두 받은 시각이며, 받는 도중이면
     * null이다.
     */
    private boolean advance(String from, String to, Instant checkedAt) {
        return jdbc.sql(
                                """
                                UPDATE venfit.app_config SET value = jsonb_build_object('cursor', ?::text, 'checkedAt', COALESCE(?::text, value ->> 'checkedAt')), version = version + 1,
                                       updated_at = now()
                                WHERE config_key = ? AND value ->> 'cursor' IS NOT DISTINCT FROM ?::text\
                                """)
                        .params(
                                to,
                                checkedAt == null ? null : checkedAt.toString(),
                                cursorKey(),
                                from)
                        .update()
                == 1;
    }

    /** 커서는 받은 메일의 번호다(어댑터의 since는 마지막으로 본 번호). 다른 수집이 앞섰으면 false. */
    private boolean receive(String token, InboxMail mail, String from) {
        // 보낸 메일과 받은 메일의 번호 체계가 달라 같은 숫자가 나오므로 받은 메일에만 접두어를 붙인다.
        String messageId = "IN:" + mail.messageId();
        if (jdbc.sql(
                                "SELECT count(*) FROM venfit.mail_message WHERE tenant_id = ? AND mailbox_id = ? AND message_id = ?")
                        .params(access.tenantId(), mailboxId, messageId)
                        .query(Integer.class)
                        .single()
                > 0) {
            return advance(from, mail.messageId(), null);
        }
        byte[] raw = erp.rawMail(token, mail.messageId());
        MailText text = new MailText(raw, true);
        // 저장소가 느려도 메일함 잠금을 쥐고 기다리지 않게 먼저 저장한다. 뒤에서 실패하면 다음 주기에 다시 받는다.
        String key = AttachmentStore.key(mailboxId, mail.messageId());
        // 원문은 받을 때마다 바이트가 달라질 수 있어, 동시에 받아도 서로 덮어쓰지 않게 내용의 해시를 붙인다.
        String rawRef = key + "-" + Hashes.sha256(raw);
        // 다시 받은 원문은 새 이름이 되므로, 첨부 저장이 실패할 때마다 쌓이지 않게 원문을 마지막에 저장한다.
        text.files().forEach((i, file) -> files.save(key + "-" + i, file));
        files.save(rawRef, raw);
        return tx.execute(status -> {
            lockMailbox();
            if (!advance(from, mail.messageId(), null)) {
                return false;
            }
            UUID rawDocId = rawDoc(key, rawRef, raw);
            ArrayNode attachments = json.valueToTree(text.attachments());
            text.files()
                    .forEach((i, file) ->
                            ((ObjectNode) attachments.get(i))
                                    .put(
                                            "rawDocId",
                                            rawDoc(key + "-" + i, key + "-" + i, file).toString()));
            UUID id =
                    jdbc.sql(
                                    """
                                    INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, in_reply_to, sender, subject, received_at, raw_doc_id, attachments, process_status)
                                    VALUES (?, 'IN', ?, ?, ?, ?, ?, ?, ?, ?::jsonb, 'LINK_WAIT') RETURNING mail_message_id\
                                    """)
                            .params(
                                    access.tenantId(),
                                    mailboxId,
                                    messageId,
                                    mail.inReplyTo(),
                                    clean(mail.from()),
                                    clean(mail.subject()),
                                    mail.receivedAt(),
                                    rawDocId,
                                    attachments.toString())
                            .query(UUID.class)
                            .single();
            link(
                    new Waiting(
                            id, rawDocId, mail.inReplyTo(), clean(mail.from()), mail.receivedAt()));
            return true;
        });
    }

    private UUID rawDoc(String key, String ref, byte[] content) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at) VALUES (?, ?, ?, ?, now()) RETURNING raw_doc_id\
                        """)
                .params(access.tenantId(), key, ref, Hashes.sha256(content))
                .query(UUID.class)
                .single();
    }

    private record Waiting(
            UUID mailMessageId,
            UUID rawDocId,
            String inReplyTo,
            String sender,
            OffsetDateTime receivedAt) {}

    private record Mail(UUID rawDocId, OffsetDateTime receivedAt) {}

    record Sent(UUID rfqVendorId, long vendorId, UUID purchaseRequestLineId) {}

    /**
     * 후보가 없는 미연결 회신 중 로그인한 담당자가 볼 수 있는 것의 message_id. 회신에는 사업장 정보가 없어(A-12) 담당자의 토큰으로 ERP에 물어본다.
     * mailMessageId가 있으면 그 회신만 본다. 물어볼 것이 없으면 ERP를 부르지 않는다. 외부 호출이라 트랜잭션 밖에서 부른다.
     */
    // shortcut: 오래된 회신이 남아 있으면 그 뒤의 메일을 모두 다시 조회한다. A-12가 사업장을 주면 저장한 값으로 거른다.
    List<String> readable(UUID mailMessageId) {
        var since =
                jdbc.sql(
                                """
                                SELECT (SELECT substr(b.message_id, 4) FROM venfit.mail_message b WHERE b.tenant_id = :tenant AND b.mailbox_id = :mailbox AND b.direction = 'IN'
                                        AND b.created_at < w.oldest ORDER BY b.created_at DESC LIMIT 1) AS since
                                FROM (SELECT min(m.created_at) AS oldest FROM venfit.mail_message m
                                      WHERE m.tenant_id = :tenant AND m.mailbox_id = :mailbox AND m.direction = 'IN' AND m.process_status = 'LINK_WAIT'
                                        AND COALESCE(m.candidate_bindings, '[]') = '[]' AND (CAST(:id AS uuid) IS NULL OR m.mail_message_id = :id)) w
                                WHERE w.oldest IS NOT NULL\
                                """)
                        .param("tenant", access.tenantId())
                        .param("mailbox", mailboxId)
                        .param("id", mailMessageId)
                        .query((rs, i) -> new String[] {rs.getString(1)})
                        .list();
        if (since.isEmpty()) {
            return List.of();
        }
        try {
            String token = access.erpToken(false);
            // 메일 서버는 사업장 권한을 보지 않을 수 있다. 권한이 없으면 ERP 조회(A-04)가 403을 준다.
            erp.findPr(token, NO_SUCH_REQUEST);
            return erp.inbox(token, mailboxId, since.getFirst()[0]).data().messages().stream()
                    .map(m -> "IN:" + m.messageId())
                    .toList();
        } catch (ApiException e) {
            if (e.code() == ErrorCode.ERP_FORBIDDEN) {
                return List.of();
            }
            throw e;
        }
    }

    /** 보낸 메일의 저장과 회신의 저장이 겹쳐 서로를 못 보는 일을 막는다. 두 트랜잭션이 처음에 부른다. */
    void lockMailbox() {
        lines.serialize("MAILBOX/" + mailboxId);
    }

    /** 발송 결과를 늦게 확인하면 회신이 먼저 와 있을 수 있다. 부른 쪽의 트랜잭션에 들어간다. */
    void linkWaiting(String sentMessageId) {
        jdbc.sql(
                        """
                        SELECT mail_message_id, raw_doc_id, in_reply_to, sender, received_at FROM venfit.mail_message
                        WHERE tenant_id = ? AND mailbox_id = ? AND direction = 'IN' AND process_status = 'LINK_WAIT' AND in_reply_to = ? ORDER BY received_at\
                        """)
                .params(access.tenantId(), mailboxId, sentMessageId)
                .query(Waiting.class)
                .list()
                .forEach(this::link);
    }

    /** 우리가 보낸 메일의 회신일 때만 연결한다. 보낸 사람이 다른 업체의 주소면 담당자가 확인할 때까지 둔다. */
    private void link(Waiting mail) {
        Sent sent =
                mail.inReplyTo() == null
                        ? null
                        : jdbc.sql(
                                        """
                                        SELECT v.rfq_vendor_id, v.vendor_id, r.purchase_request_line_id
                                        FROM venfit.mail_message o JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = o.rfq_vendor_id JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                        WHERE o.tenant_id = ? AND o.mailbox_id = ? AND o.direction = 'OUT' AND o.message_id = ?\
                                        """)
                                .params(access.tenantId(), mailboxId, mail.inReplyTo())
                                .query(Sent.class)
                                .optional()
                                .orElse(null);
        if (sent == null
                || lines.lock(sent.purchaseRequestLineId()).closed()
                || !lines.rfqOpen(sent.rfqVendorId())) {
            candidates(mail, sent == null ? null : sent.rfqVendorId(), "종료된 견적요청");
            return;
        }
        if (excluded(mail.mailMessageId(), sent.rfqVendorId())) {
            candidates(mail, sent.rfqVendorId(), "담당자가 제외한 업체");
            return;
        }
        if (fromAnotherVendor(mail, sent.vendorId())) {
            candidates(mail, sent.rfqVendorId(), "발신자가 다른 업체");
            return;
        }
        link(mail.mailMessageId(), List.of(sent), SYSTEM);
    }

    /** 담당자가 이 회신의 후보에서 뺀 업체인지. */
    boolean excluded(UUID mailMessageId, UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.work_record WHERE tenant_id = ? AND target_type = 'MAIL_MESSAGE' AND target_id = ?
                                       AND kind = 'STATUS_CHANGED' AND detail ->> 'excluded_rfq_vendor_id' = CAST(? AS text))\
                        """)
                .params(access.tenantId(), mailMessageId, rfqVendorId)
                .query(Boolean.class)
                .single();
    }

    /** 다른 업체에만 쓴 주소인지. 처음 보는 주소는 같은 업체의 다른 담당자일 수 있어 false다. */
    private boolean fromAnotherVendor(Waiting mail, long vendorId) {
        return jdbc.sql(
                        "SELECT COALESCE(bool_and(v.vendor_id <> :vendor), false) FROM venfit.rfq_vendor v WHERE v.tenant_id = :tenant AND"
                                + FROM_VENDOR)
                .param("vendor", vendorId)
                .param("tenant", access.tenantId())
                .param("sender", address(mail.sender()))
                .query(Boolean.class)
                .single();
    }

    /**
     * 연결하는 순간 그 업체가 들어가는 전송 묶음이 하나라도 끝난 업체. 재반영 묶음이 열려 있어도 앞 전송이 끝났으면 전송 뒤의 회신이다. 추가 묶음은 고른 업체만
     * 담는다. 품목행을 잠근 채 읽어 전송 완료와 엇갈리지 않는다.
     */
    private Set<UUID> transferred(List<UUID> vendors) {
        return jdbc.sql(
                        """
                        SELECT DISTINCT v.rfq_vendor_id FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        JOIN venfit.draft d ON d.purchase_request_line_id = r.purchase_request_line_id AND d.kind = 'ERP_TRANSFER' AND d.status = 'DONE'
                        WHERE v.rfq_vendor_id IN (:vendors)
                          AND (d.context -> 'scopeVendorIds' IS NULL OR jsonb_exists(d.context -> 'scopeVendorIds', v.rfq_vendor_id::text))\
                        """)
                .param("vendors", vendors)
                .query(UUID.class)
                .set();
    }

    /** 메일을 이 업체에 연결할 때 그 업체의 전송이 끝나 있었는지. mail_message.after_handoff는 메일에 하나라 업체별로는 연결 기록을 본다. */
    public static String afterHandoff(String mailMessageId, String rfqVendorId) {
        return " EXISTS (SELECT 1 FROM venfit.work_record hw WHERE hw.target_type = 'MAIL_MESSAGE' AND hw.target_id = "
                + mailMessageId
                + " AND hw.kind = 'REPLY_RECEIVED' AND hw.detail ->> 'rfq_vendor_id' = "
                + rfqVendorId
                + "::text AND hw.detail ->> 'after_handoff' = 'true') ";
    }

    /**
     * 연결을 저장하고 업체를 회신 도착으로 바꾼다. 업체가 여럿이면 메일의 rfq_vendor_id는 비우고 mail_message_link로만 남긴다. 부른 쪽이 메일함과
     * 품목행을 잠그고 끝난 견적요청이 아닌지 확인한다.
     */
    void link(UUID mailMessageId, List<Sent> vendors, String linkedBy) {
        List<UUID> vendorIds = vendors.stream().map(Sent::rfqVendorId).toList();
        Set<UUID> transferred = transferred(vendorIds);
        Mail mail =
                jdbc.sql(
                                """
                                UPDATE venfit.mail_message m SET process_status = 'LINKED', linked_by = :by, rfq_vendor_id = CAST(:only AS uuid), candidate_bindings = NULL, updated_at = now(),
                                       after_handoff = :afterHandoff,
                                       is_late = EXISTS (SELECT 1 FROM venfit.rfq_vendor v WHERE v.rfq_vendor_id IN (:vendors) AND m.received_at > v.reply_deadline)
                                WHERE m.mail_message_id = :id RETURNING raw_doc_id, received_at\
                                """)
                        .param("afterHandoff", !transferred.isEmpty())
                        .param("by", linkedBy)
                        .param(
                                "only",
                                vendors.size() == 1 ? vendors.getFirst().rfqVendorId() : null)
                        .param("vendors", vendorIds)
                        .param("id", mailMessageId)
                        .query(Mail.class)
                        .single();
        for (Sent sent : vendors) {
            jdbc.sql(
                            "INSERT INTO venfit.mail_message_link (tenant_id, mail_message_id, rfq_vendor_id, linked_by, created_at) VALUES (?, ?, ?, ?, clock_timestamp())")
                    .params(access.tenantId(), mailMessageId, sent.rfqVendorId(), linkedBy)
                    .update();
            jdbc.sql(
                            """
                            UPDATE venfit.rfq_vendor SET last_reply_at = GREATEST(last_reply_at, ?), updated_at = now(),
                                   status = CASE WHEN status IN ('SEND_RESULT_WAIT', 'REPLY_WAIT', 'REPLY_CHECK_WAIT', 'NO_REPLY', 'DEADLINE_DECISION_WAIT')
                                                 THEN 'REPLIED_NO_QUOTE' ELSE status END
                            WHERE rfq_vendor_id = ?\
                            """)
                    .params(mail.receivedAt(), sent.rfqVendorId())
                    .update();
            closeReminders(sent.rfqVendorId());
            records.add(
                    "REPLY_RECEIVED",
                    SYSTEM.equals(linkedBy) ? "EVENT_HANDLER" : "USER",
                    linkedBy,
                    sent.purchaseRequestLineId(),
                    "MAIL_MESSAGE",
                    mailMessageId,
                    Map.of(
                            "vendor_id",
                            sent.vendorId(),
                            "rfq_vendor_id",
                            sent.rfqVendorId(),
                            "raw_doc_id",
                            mail.rawDocId(),
                            "after_handoff",
                            transferred.contains(sent.rfqVendorId())));
        }
    }

    /** 보내는 중인 독촉은 결과를 확인해야 하므로 두고, 아직 보내지 않은 것만 끝낸다. */
    private void closeReminders(UUID rfqVendorId) {
        jdbc.sql(
                        """
                        UPDATE venfit.draft SET status = 'CLOSED', updated_at = now()
                        WHERE rfq_vendor_id = ? AND kind = 'REMINDER_MAIL' AND status IN ('WRITING', 'APPROVAL_WAIT')\
                        """)
                .param(rfqVendorId)
                .update();
    }

    /**
     * referenced는 회신이 가리키지만 자동으로 연결하지 않은 업체이고 conflict는 그 이유다. 보내기 전에 온 메일과 담당자가 같은 단서로 제외한 업체는 후보가
     * 아니다. 5분은 메일 서버와의 시계 차이다.
     */
    private void candidates(Waiting mail, UUID referenced, String conflict) {
        jdbc.sql(
                        ("""
                        UPDATE venfit.mail_message SET updated_at = now(), candidate_bindings = (
                            SELECT COALESCE(jsonb_agg(jsonb_strip_nulls(jsonb_build_object('rfqId', r.rfq_id, 'rfqVendorId', v.rfq_vendor_id, 'vendorName', c.vendor_name,
                                   'purchaseRequestLineId', r.purchase_request_line_id,
                                   'clue', CASE WHEN v.rfq_vendor_id = :referenced THEN '보낸 메일의 회신' ELSE '보낸 사람 주소가 같음' END,
                                   'conflict', CASE WHEN v.rfq_vendor_id = :referenced THEN :conflict END))), '[]')
                            FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                            JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                            JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                            LEFT JOIN common_mirror.vendor c ON c.vendor_id = v.vendor_id
                            WHERE v.tenant_id = :tenant AND (v.rfq_vendor_id = :referenced OR (\
                        """
                                        + FROM_VENDOR
                                        + """
                                                  AND r.status = 'OPEN' AND l.closed_at IS NULL AND p.deleted_at IS NULL
                                                  AND COALESCE(v.sent_at, CASE WHEN v.status = 'SEND_RESULT_WAIT' THEN v.updated_at END)
                                                      <= mail_message.received_at + interval '5 minutes'))
                                                  AND NOT EXISTS (SELECT 1 FROM venfit.work_record w WHERE w.tenant_id = v.tenant_id AND w.target_type = 'MAIL_MESSAGE'
                                                                  AND w.target_id = mail_message.mail_message_id AND w.kind = 'STATUS_CHANGED'
                                                                  AND w.detail ->> 'excluded_rfq_vendor_id' = CAST(v.rfq_vendor_id AS text)
                                                                  AND w.detail ->> 'clue' = CASE WHEN v.rfq_vendor_id = :referenced THEN '보낸 메일의 회신' ELSE '보낸 사람 주소가 같음' END))
                                        WHERE mail_message_id = :id\
                                        """)
                                .replace(":referenced", "CAST(:referenced AS uuid)")
                                .replace(":conflict", "CAST(:conflict AS text)"))
                .param("referenced", referenced)
                .param("conflict", conflict)
                .param("tenant", access.tenantId())
                .param("sender", address(mail.sender()))
                .param("id", mail.mailMessageId())
                .update();
    }

    private static String address(String sender) {
        try {
            return new InternetAddress(sender).getAddress();
        } catch (AddressException | NullPointerException e) {
            return "";
        }
    }

    /** PostgreSQL은 문자열에 NUL을 저장하지 못한다. 메일 한 통 때문에 수집이 멈추지 않게 지운다. */
    private static String clean(String value) {
        return value == null ? null : value.replace("\0", "");
    }
}
