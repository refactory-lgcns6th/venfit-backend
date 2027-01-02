package com.venfit.backend.quote;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.quote.QuoteExtractor.Extracted;
import com.venfit.backend.quote.QuoteExtractor.Field;
import com.venfit.backend.quote.QuoteExtractor.Fields;
import com.venfit.backend.quote.QuoteSupport.LineInfo;
import com.venfit.backend.quote.QuoteSupport.Mismatch;
import com.venfit.backend.rfq.Documents;
import com.venfit.backend.rfq.Replies;
import com.venfit.backend.rfq.ReplyCollector;
import com.venfit.backend.rfq.RfqLines;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 견적판 생성(open), 추출·검증(T-16), 상세 조회(U-070). */
@Service
public class Quotes {

    private static final Pattern NUMBER_TOKEN =
            Pattern.compile("(?<!\\d)\\d+(?:[,\\s]\\d{3})*(?:\\.\\d+)?(?!\\d)");
    private static final String POUND_OR_DOLLAR =
            "(?:영국\\h*+|미국\\h*+|미\\h*+)?(?:파운드(?!리|\\h*+\\(?\\h*+lbs?\\b)|달러)";
    // shortcut: 원화(KRW)와 기존 외화(USD·EUR·JPY·CNY)에 파운드(GBP)·달러 표기만 추가함, 기타 외화가 필요할 때 확장
    private static final Pattern FOREIGN_CURRENCY =
            Pattern.compile(
                    "(?i)(?<![A-Z-])(?:USD|EUR|JPY|CNY|GBP)(?![A-Z-])"
                            + "|[$€¥£￡]"
                            + "|\\b(?:pounds?\\h++sterling|british\\h++pounds?|us\\h++dollars?)\\b"
                            + "|(?:\\d\\h*+|(?:통화|단위|단가|공급가액|공급가|금액|합계|총액)"
                            + "(?:\\h*+(?:코드|단위))?\\h*+(?:[:：=]\\s*+|\\h*+))"
                            + POUND_OR_DOLLAR
                            + "|\\(\\h*+"
                            + POUND_OR_DOLLAR
                            + "\\h*+\\)"
                            + "|[|]\\h*+"
                            + POUND_OR_DOLLAR
                            + "\\h*+[|]"
                            + "|\\d\\h*+(?:유로|엔|위안)");
    private static final Pattern WON_MARK =
            Pattern.compile(
                    "(?i)[₩￦]|(?<![A-Z])KRW(?![A-Z])|\\d\\h*+원(?!산지)|(?<![가-힣])원(?:화|(?![가-힣]))");
    private static final Pattern WON_UNIT =
            Pattern.compile("(?:단위\\s*[:：]?|\\()\\s*(?:천|만|백만|억)\\s*원");
    private static final Pattern SCALED = Pattern.compile("\\s*(?:[천백만억]|[KkMm](?![A-Za-z]))");
    private static final Pattern TOTAL_LABEL = Pattern.compile("(?i)합계|총|최종|견적\\s*금액|total");
    private static final Pattern DATE_SEP =
            Pattern.compile("(\\d{4})[.\\-/](\\d{1,2})[.\\-/](\\d{1,2})");
    private static final Pattern DATE_KR =
            Pattern.compile("(\\d{4})\\s*년\\s*(\\d{1,2})\\s*월\\s*(\\d{1,2})\\s*일");

    /** 허용 원화 금액 형식: 196000, 196,000(3자리 묶음), 앞 ₩ 하나 또는 뒤 원·KRW 하나. */
    private static final Pattern STRICT_WON_AMOUNT =
            Pattern.compile(
                    "^(?:₩\\s*(?<numA>(?:\\d+|\\d{1,3}(?:,\\d{3})+)(?:\\.\\d+)?)|(?<numB>(?:\\d+|\\d{1,3}(?:,\\d{3})+)(?:\\.\\d+)?)(?:\\s*(?:원|KRW))?)$");

    private static final Pattern STRICT_DECIMAL_TEXT =
            Pattern.compile("^(?:\\d+|\\d{1,3}(?:,\\d{3})+)(?:\\.\\d+)?$");
    private static final int MIN_LEAD_TIME_DAYS = 1;
    private static final int MAX_LEAD_TIME_DAYS = 3650;
    private static final LocalDate MIN_DATE = LocalDate.of(2000, 1, 1);
    private static final LocalDate MAX_DATE = LocalDate.of(2100, 12, 31);
    public static final Set<String> PATCHABLE_FIELDS =
            Set.of(
                    "vendorQuoteNo",
                    "rawItemText",
                    "quotedQty",
                    "uom",
                    "finalAmount",
                    "unitPrice",
                    "deliveryDate",
                    "leadTimeDays",
                    "leadTimeBasis",
                    "deliveryRaw",
                    "moq",
                    "priceTerms",
                    "paymentTerms",
                    "validUntil",
                    "itemMatch");

    private final JdbcClient jdbc;
    private final QuoteSupport support;
    private final QuoteComparisons comparisons;
    private final Tasks tasks;
    private final ObjectProvider<MailTexts> mailTextsProvider;
    private final ObjectProvider<QuoteExtractor> extractorProvider;
    private final Documents documents;
    private final TransactionTemplate tx;

    Quotes(
            JdbcClient jdbc,
            QuoteSupport support,
            QuoteComparisons comparisons,
            Tasks tasks,
            ObjectProvider<MailTexts> mailTextsProvider,
            ObjectProvider<QuoteExtractor> extractorProvider,
            Documents documents,
            PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.support = support;
        this.comparisons = comparisons;
        this.tasks = tasks;
        this.mailTextsProvider = mailTextsProvider;
        this.extractorProvider = extractorProvider;
        this.documents = documents;
        this.tx = new TransactionTemplate(txManager);
    }

    /** LINKED이고 QUOTE/SUPPLEMENT/REVISED_QUOTE인 회신마다 연결된 업체별로 quote 한 행을 만든다. */
    public UUID open(UUID mailMessageId) {
        boolean hasBody = hasBody(mailMessageId);
        return tx.execute(status -> open(mailMessageId, hasBody));
    }

    /** 부르는 쪽이 잠금을 쥐고 있을 수 있어 본문이 있는지는 미리 읽어 넘긴다. */
    @Transactional
    public UUID open(UUID mailMessageId, boolean hasBody) {
        UUID tenantId = support.tenantId();
        MailRow mail =
                jdbc.sql(
                                """
                                SELECT mail_message_id, rfq_vendor_id, direction, process_status, reply_type,
                                       attachments::text AS attachments, received_at
                                FROM venfit.mail_message
                                WHERE mail_message_id = ? AND tenant_id = ?\
                                """)
                        .params(mailMessageId, tenantId)
                        .query((rs, i) ->
                                new MailRow(
                                        rs.getObject("mail_message_id", UUID.class),
                                        rs.getObject("rfq_vendor_id", UUID.class),
                                        rs.getString("direction"),
                                        rs.getString("process_status"),
                                        rs.getString("reply_type"),
                                        rs.getString("attachments"),
                                        rs.getObject("received_at", OffsetDateTime.class)))
                        .optional()
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "메일을 찾을 수 없습니다."));

        if (!"IN".equals(mail.direction()) || !"LINKED".equals(mail.processStatus())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "견적을 생성할 수 없는 메일 상태입니다.");
        }
        String relation =
                switch (mail.replyType() == null ? "" : mail.replyType()) {
                    case "QUOTE" -> "ORIGINAL";
                    case "SUPPLEMENT" -> "SUPPLEMENT";
                    case "REVISED_QUOTE" -> "REVISED";
                    default ->
                            throw new ApiException(ErrorCode.VALIDATION_FAILED, "견적 회신 분류가 아닙니다.");
                };

        List<UUID> vendorIds =
                jdbc.sql(
                                """
                                SELECT rfq_vendor_id
                                FROM venfit.mail_message_link
                                WHERE mail_message_id = ? AND tenant_id = ?
                                ORDER BY rfq_vendor_id ASC\
                                """)
                        .params(mailMessageId, tenantId)
                        .query(UUID.class)
                        .list();
        if (vendorIds.isEmpty() && mail.rfqVendorId() != null) {
            vendorIds = List.of(mail.rfqVendorId());
        }
        if (vendorIds.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "견적을 생성할 수 없는 메일 상태입니다.");
        }

        // 교착 방지를 위해 연결된 모든 품목행을 ID 순서로 먼저 잠근 뒤 업체를 잠근다.
        List<UUID> lineIds =
                jdbc.sql(
                                """
                                SELECT DISTINCT r.purchase_request_line_id
                                FROM venfit.rfq_vendor rv
                                JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                                WHERE rv.rfq_vendor_id = ANY(?) AND rv.tenant_id = ?
                                ORDER BY r.purchase_request_line_id ASC\
                                """)
                        .params(vendorIds.toArray(UUID[]::new), tenantId)
                        .query(UUID.class)
                        .list();
        for (UUID lineId : lineIds) {
            jdbc.sql(
                            "SELECT 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ? AND tenant_id = ? FOR UPDATE")
                    .params(lineId, tenantId)
                    .query(Integer.class)
                    .optional();
        }

        List<Map<?, ?>> pdfs = allowedPdfs(mail.attachments());
        // PDF가 여러 개면 어느 것이 견적서인지 담당자가 고를 때까지 비워 둔다.
        UUID rawDocId = pdfs.size() == 1 ? rawDocId(pdfs.getFirst()) : null;
        String convertStatus =
                !pdfs.isEmpty()
                        ? "PENDING"
                        : !blockedDocuments(mail.attachments()).isEmpty() ? "BLOCKED" : "CONVERTED";
        // 견적서일 수 있는 첨부가 막혔으면 본문만 읽어 유효로 만들지 않는다. 담당자가 원문을 보고 값을 채운다(U-127).
        boolean blocked = "BLOCKED".equals(convertStatus);
        String[] missing =
                blocked
                        ? evaluateValidity(
                                        false, null, null, null, null, null, null, null, null,
                                        Map.of())
                                .missingFields()
                                .toArray(String[]::new)
                        : null;
        UUID firstQuoteId = null;

        for (UUID rfqVendorId : vendorIds) {
            // 늦게 온 회신을 연결한 뒤에 기한을 늘려도(U-063) 늦은 것은 그대로다. 연결할 때의 기한으로 본다.
            VendorDeadline vendor =
                    jdbc.sql(
                                    """
                                    SELECT COALESCE((SELECT CAST(NULLIF(w.detail ->> 'previous_deadline', 'null') AS timestamptz) FROM venfit.work_record w
                                                     WHERE w.tenant_id = v.tenant_id AND w.target_type = 'RFQ_VENDOR' AND w.target_id = v.rfq_vendor_id
                                                       AND w.detail ->> 'deadline_action' = 'EXTEND'
                                                       AND CAST(w.detail ->> 'extended_at' AS timestamptz) > (SELECT k.created_at FROM venfit.mail_message_link k WHERE k.mail_message_id = ? AND k.rfq_vendor_id = v.rfq_vendor_id)
                                                     ORDER BY w.work_record_id LIMIT 1), v.reply_deadline) AS reply_deadline,
                                           (SELECT r.purchase_request_line_id FROM venfit.rfq r WHERE r.rfq_id = v.rfq_id) AS line_id
                                    FROM venfit.rfq_vendor v
                                    WHERE v.rfq_vendor_id = ? AND v.tenant_id = ?
                                    FOR UPDATE OF v\
                                    """)
                            .params(mailMessageId, rfqVendorId, tenantId)
                            .query((rs, i) ->
                                    new VendorDeadline(
                                            rs.getObject("reply_deadline", OffsetDateTime.class),
                                            rs.getObject("line_id", UUID.class)))
                            .optional()
                            .orElseThrow(() ->
                                    new ApiException(ErrorCode.NOT_FOUND, "견적요청 업체를 찾을 수 없습니다."));

            UUID existing =
                    jdbc.sql(
                                    """
                                    SELECT quote_id FROM venfit.quote
                                    WHERE tenant_id = ? AND mail_message_id = ? AND rfq_vendor_id = ?
                                    ORDER BY version_no DESC
                                    LIMIT 1\
                                    """)
                            .params(tenantId, mailMessageId, rfqVendorId)
                            .query(UUID.class)
                            .optional()
                            .orElse(null);
            if (existing != null) {
                if (firstQuoteId == null) {
                    firstQuoteId = existing;
                }
                continue;
            }

            PrevQuote prev =
                    jdbc.sql(
                                    """
                                    SELECT quote_id, version_no
                                    FROM venfit.quote
                                    WHERE rfq_vendor_id = ?
                                    ORDER BY version_no DESC
                                    LIMIT 1\
                                    """)
                            .param(rfqVendorId)
                            .query((rs, i) ->
                                    new PrevQuote(
                                            rs.getObject("quote_id", UUID.class),
                                            rs.getInt("version_no")))
                            .optional()
                            .orElse(null);

            int nextVersion = prev == null ? 1 : prev.versionNo() + 1;
            UUID prevQuoteId = prev == null ? null : prev.quoteId();
            String lateDecision =
                    isAfterDeadline(mail.receivedAt(), vendor.replyDeadline()) ? "PENDING" : null;

            UUID created =
                    jdbc.sql(
                                    """
                                    INSERT INTO venfit.quote (
                                        tenant_id, rfq_vendor_id, version_no, prev_quote_id, relation,
                                        mail_message_id, raw_doc_id, convert_status,
                                        source_locations, field_status, status, missing_fields, is_latest, late_decision,
                                        created_at, updated_at
                                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, '{}'::jsonb, '{}'::jsonb, ?, ?, false, ?, clock_timestamp(), clock_timestamp())
                                    RETURNING quote_id\
                                    """)
                            .params(
                                    tenantId,
                                    rfqVendorId,
                                    nextVersion,
                                    prevQuoteId,
                                    relation,
                                    mailMessageId,
                                    rawDocId,
                                    convertStatus,
                                    blocked ? "INCOMPLETE" : "REVIEWING",
                                    missing,
                                    lateDecision)
                            .query(UUID.class)
                            .single();
            if (blocked
                    && decideLatestStatus(
                                    created,
                                    rfqVendorId,
                                    mail.receivedAt(),
                                    lateDecision != null,
                                    false,
                                    false)
                            .markVendorReview()) {
                jdbc.sql(
                                "UPDATE venfit.rfq_vendor SET status = 'QUOTE_REVIEW', updated_at = now() WHERE rfq_vendor_id = ? AND status = 'QUOTED'")
                        .param(rfqVendorId)
                        .update();
            }
            if (blocked) {
                support.notifyValidation(created, tenantId);
            }
            if (rawDocId != null || "CONVERTED".equals(convertStatus) && hasBody) {
                enqueueExtract(
                        "MAIL_RECEIVED",
                        created.toString(),
                        created,
                        rawDocId,
                        vendor.lineId(),
                        "SYSTEM");
            }
            if (firstQuoteId == null) {
                firstQuoteId = created;
            }
        }
        return firstQuoteId;
    }

    /** 첨부가 없는 회신을 읽지 않던 때(#328) 작업 없이 멈춘 견적을 등록한다. 같은 견적은 eventId가 같아 한 번만 등록된다. */
    // shortcut: 뜰 때마다 본다, 멈춘 견적이 없는 것을 확인하면 지운다
    public void enqueueUnreadMails() {
        // 잠금을 잡고 저장소를 기다리지 않게 원문을 먼저 읽고, 견적마다 다시 확인하며 등록한다.
        unreadMails(null, "").stream()
                .filter(u ->
                        isMailOnly(loadSource(u.quoteId(), support.tenantId()))
                                && hasBody(u.mailMessageId()))
                .forEach(u ->
                        tx.executeWithoutResult(status ->
                                // 견적을 바꾸는 다른 처리와 같은 순서로 품목행을 먼저 잠근다.
                                unreadMails(u.quoteId(), " FOR UPDATE OF l, q")
                                        .forEach(locked ->
                                                enqueueExtract(
                                                        "MAIL_RECEIVED",
                                                        locked.quoteId().toString(),
                                                        locked.quoteId(),
                                                        null,
                                                        locked.lineId(),
                                                        "SYSTEM"))));
    }

    private record Unread(UUID quoteId, UUID mailMessageId, UUID lineId) {}

    private List<Unread> unreadMails(UUID quoteId, String lock) {
        return jdbc.sql(
                        """
                        SELECT q.quote_id, q.mail_message_id, l.purchase_request_line_id AS line_id
                        FROM venfit.quote q
                        JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = q.rfq_vendor_id
                        JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                        WHERE q.tenant_id = :tenant AND q.status = 'REVIEWING' AND q.convert_status = 'CONVERTED' AND q.raw_doc_id IS NULL
                          AND (CAST(:quoteId AS uuid) IS NULL OR q.quote_id = :quoteId)
                          AND l.closed_at IS NULL
                          AND NOT EXISTS (SELECT 1 FROM venfit.task_run t WHERE t.tenant_id = q.tenant_id AND t.task = 'QUOTE_EXTRACT'
                                          AND t.payload ->> 'quoteId' = q.quote_id::text)\
                        """
                                + lock)
                .param("tenant", support.tenantId())
                .param("quoteId", quoteId)
                .query(Unread.class)
                .list();
    }

    private boolean hasBody(UUID mailMessageId) {
        MailTexts mailTexts = mailTextsProvider.getIfAvailable();
        return mailTexts != null && Replies.hasBody(mailMessageId, mailTexts::body);
    }

    private void enqueueExtract(
            String startKind,
            String eventId,
            UUID quoteId,
            UUID rawDocId,
            UUID lineId,
            String actor) {
        tasks.enqueue(
                new Tasks.TaskCommand(
                        startKind,
                        eventId,
                        "QUOTE_EXTRACT",
                        lineId,
                        actor,
                        rawDocId == null
                                ? Map.of("quoteId", quoteId.toString())
                                : Map.of(
                                        "quoteId",
                                        quoteId.toString(),
                                        "rawDocId",
                                        rawDocId.toString())));
    }

    /** T-16: 견적 추출 및 코드 검증. */
    public ExtractResponse extract(UUID quoteId, ExtractRequest req, UUID headerLineId) {
        return extract(quoteId, req, headerLineId, null, null, true);
    }

    /** markFailed가 거짓이면 추출하지 못해도 견적 상태를 바꾸지 않는다. 다시 가져간 작업인지는 부르는 쪽만 알 수 있다. */
    ExtractResponse extract(
            UUID quoteId,
            ExtractRequest req,
            UUID headerLineId,
            UUID taskRunId,
            String traceId,
            boolean markFailed) {
        UUID tenantId = support.tenantId();
        QuoteContext ctx = loadContext(quoteId, tenantId);
        RfqLines.requireSameLine(headerLineId, ctx.lineId());
        if (req != null
                && req.mailMessageId() != null
                && !req.mailMessageId().equals(ctx.mailMessageId())) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "견적에 연결된 메일과 요청 메일이 다릅니다.",
                    List.of("mailMessageId"));
        }
        if (req != null) {
            rejectNul(req.mdStorageRef(), "mdStorageRef");
        }
        // PDF를 바꾸기 전에 시작한 추출이 늦게 와도 바뀐 PDF의 값으로 저장하지 않는다.
        Source source = loadSource(quoteId, tenantId);
        UUID readDocId = req == null ? null : req.rawDocId();
        if (readDocId != null && !readDocId.equals(source.rawDocId())) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "읽은 PDF가 지금 고른 견적서가 아닙니다.", List.of("rawDocId"));
        }
        if (source.selectionRequired()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "PDF가 여러 개라 담당자가 견적서를 골라야 합니다.");
        }
        if (readDocId == null && source.pdfs().size() > 1) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "PDF가 여러 개라 어느 PDF를 읽었는지 필요합니다.",
                    List.of("rawDocId"));
        }
        if (isExtracted(ctx.status())) {
            rejectReplaced(quoteId);
            return toExtractResponse(loadQuoteRow(quoteId, tenantId));
        }

        QuoteExtractor extractor = extractorProvider.getIfAvailable();
        if (extractor == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "견적 추출기를 사용할 수 없습니다.");
        }
        if (ctx.itemName() == null || ctx.itemName().isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "품목명이 없어 견적을 추출할 수 없습니다.");
        }

        MailTexts mailTexts = mailTextsProvider.getIfAvailable();
        // 메일 원문은 CRLF, 추출기가 준 조각은 LF일 수 있어 줄바꿈을 맞춘다.
        String mailBody = lf(mailTexts == null ? null : mailTexts.body(ctx.mailMessageId()));
        // shortcut: 저장해 둔 변환본이 없으면 mdStorageRef를 저장 위치가 아니라 마크다운 원문으로 본다, 변환을 모두 백엔드가 하게 되면
        // 뺀다(#224)
        String markdown =
                source.mdRawDocId() != null
                        ? lf(
                                new String(
                                        documents.content(source.mdRawDocId()),
                                        StandardCharsets.UTF_8))
                        : req == null || req.mdStorageRef() == null || req.mdStorageRef().isBlank()
                                ? null
                                : lf(req.mdStorageRef());

        if (!"CONVERTED".equals(ctx.convertStatus())
                && (markdown == null || !markdown.contains("\n"))) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "견적서 첨부를 아직 읽지 않아 값을 확정할 수 없습니다.",
                    source.mdRawDocId() == null ? List.of("mdStorageRef") : List.of());
        }

        String itemCode =
                ctx.erpItemCode() == null || ctx.erpItemCode().isBlank()
                        ? null
                        : ctx.erpItemCode().trim();
        Object specs =
                ctx.specs() == null
                                || ctx.specs() instanceof Map<?, ?> m && m.isEmpty()
                                || ctx.specs() instanceof List<?> l && l.isEmpty()
                                || ctx.specs() instanceof String s && s.isBlank()
                        ? null
                        : ctx.specs();
        var request =
                new QuoteExtractor.Request(
                        taskRunId,
                        ctx.purchaseRequestId(),
                        ctx.lineId(),
                        mailBody,
                        markdown,
                        ctx.itemName().trim(),
                        itemCode,
                        specs);

        Extracted extracted;
        try {
            extracted = extractor.extract(request, traceId);
        } catch (RuntimeException e) {
            if (!markFailed) {
                throw e;
            }
            tx.executeWithoutResult(status -> {
                jdbc.sql(
                                "SELECT 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ? AND tenant_id = ? FOR UPDATE")
                        .params(ctx.lineId(), tenantId)
                        .query(Integer.class)
                        .optional();
                jdbc.sql(
                                "SELECT 1 FROM venfit.rfq_vendor WHERE rfq_vendor_id = ? AND tenant_id = ? FOR UPDATE")
                        .params(ctx.rfqVendorId(), tenantId)
                        .query(Integer.class)
                        .optional();
                int updated =
                        jdbc.sql(
                                        """
                                        UPDATE venfit.quote SET status = 'EXTRACT_FAILED', updated_at = clock_timestamp()
                                        WHERE quote_id = ? AND tenant_id = ? AND status IN ('REVIEWING', 'EXTRACT_FAILED') AND raw_doc_id IS NOT DISTINCT FROM ?\
                                        """)
                                .params(quoteId, tenantId, source.rawDocId())
                                .update();
                if (updated == 1) {
                    support.notifyValidation(quoteId, tenantId);
                }
            });
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "견적 추출 중 오류가 발생했습니다.", e);
        }

        rejectNulInExtracted(extracted);
        return tx.execute(txStatus ->
                saveVerified(
                        quoteId,
                        tenantId,
                        ctx,
                        source,
                        readDocId != null,
                        mailBody,
                        markdown,
                        extracted));
    }

    /** U-070: 견적판 상세 조회. */
    @Transactional(readOnly = true)
    public QuoteDetail detail(UUID quoteId) {
        return detail(quoteId, true);
    }

    private QuoteDetail detail(UUID quoteId, boolean includeConversionFailure) {
        CurrentUser buyer = support.requireBuyer();
        QuoteRow row =
                jdbc.sql(
                                """
                                SELECT q.quote_id, q.rfq_vendor_id, q.version_no, q.prev_quote_id, q.relation,
                                       q.convert_status, q.status, q.is_latest,
                                       (rv.first_valid_quote_id = q.quote_id) AS is_first_valid,
                                       q.vendor_quote_no, q.raw_item_text, q.item_match::text AS item_match,
                                       q.quoted_qty, q.uom, q.final_amount, q.unit_price,
                                       q.delivery_date, q.lead_time_days, q.lead_time_basis, q.delivery_raw,
                                       q.moq, q.price_terms, q.payment_terms, q.valid_until,
                                       q.field_status::text AS field_status,
                                       q.source_locations::text AS source_locations,
                                       q.missing_fields
                                FROM venfit.quote q
                                JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = q.rfq_vendor_id
                                JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE q.quote_id = ? AND q.tenant_id = ? AND pr.buyer_emp_no = ?\
                                """)
                        .params(quoteId, support.tenantId(), buyer.empNo())
                        .query(this::mapQuoteRow)
                        .optional()
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "견적을 찾을 수 없습니다."));

        Source source = loadSource(quoteId, support.tenantId());
        return new QuoteDetail(
                row.quoteId(),
                row.rfqVendorId(),
                row.versionNo(),
                row.prevQuoteId(),
                row.relation(),
                row.convertStatus(),
                includeConversionFailure && "FAILED".equals(row.convertStatus())
                        ? conversionFailure(quoteId, source.rawDocId())
                        : null,
                row.status(),
                row.isLatest(),
                row.isFirstValid(),
                row.vendorQuoteNo(),
                row.rawItemText(),
                row.itemMatch(),
                QuoteSupport.qty(row.quotedQty()),
                row.uom(),
                QuoteSupport.money(row.finalAmount()),
                QuoteSupport.money(row.unitPrice()),
                row.deliveryDate(),
                row.leadTimeDays(),
                row.leadTimeBasis(),
                row.deliveryRaw(),
                QuoteSupport.qty(row.moq()),
                row.priceTerms(),
                row.paymentTerms(),
                row.validUntil(),
                row.fieldStatus(),
                row.sourceLocations(),
                row.missingFields(),
                QuoteSupport.extractMismatches(row.fieldStatus()),
                source.mailMessageId(),
                source.rawDocId(),
                source.selectionRequired(),
                source.pdfs().stream()
                        .map(a ->
                                new SourceCandidate(
                                        rawDocId(a),
                                        firstString(a, "name"),
                                        source.attachments().indexOf(a)))
                        .toList(),
                source.blocked().stream()
                        .map(a ->
                                new BlockedAttachment(
                                        firstString(a, "name"), firstString(a, "blockedReason")))
                        .toList());
    }

    private ConversionFailure conversionFailure(UUID quoteId, UUID rawDocId) {
        return jdbc.sql(
                        """
                        SELECT code, message FROM (
                            SELECT t.result ->> 'reason' AS code, t.result ->> 'message' AS message
                            FROM venfit.task_run t JOIN venfit.quote q ON q.tenant_id = t.tenant_id
                              AND t.payload ->> 'quoteId' = q.quote_id::text AND t.payload ->> 'rawDocId' = q.raw_doc_id::text
                            WHERE q.tenant_id = ? AND q.quote_id = ? AND q.raw_doc_id = ? AND q.convert_status = 'FAILED'
                              AND t.task = 'QUOTE_EXTRACT'
                            ORDER BY t.created_at DESC, t.updated_at DESC, t.task_run_id DESC LIMIT 1
                        ) latest WHERE code = 'UNREADABLE_PDF' AND message IS NOT NULL
                        """)
                .params(support.tenantId(), quoteId, rawDocId)
                .query(ConversionFailure.class)
                .optional()
                .orElse(null);
    }

    /**
     * 견적요청의 업체별 최신 견적판. 비교와 같이 기한 뒤 견적은 반영하기로 했을 때만 앞 견적을 대신하고, 순서는 회신을 받은 시각으로 본다. 다른 견적이 없으면 결정
     * 대기나 거절한 견적도 보인다. PDF를 바꿔 대체한 판은 뺀다.
     */
    public List<QuoteDetail> latestByVendor(UUID rfqId) {
        return jdbc
                .sql(
                        """
                        SELECT (SELECT q.quote_id FROM venfit.quote q JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                                WHERE q.rfq_vendor_id = v.rfq_vendor_id AND NOT\
                        """
                                + QuoteComparisons.replaced("q")
                                + """
                                        ORDER BY (q.late_decision IS NULL OR q.late_decision = 'ACCEPTED') DESC, q.status <> 'SUPERSEDED' DESC,
                                                 m.received_at DESC NULLS LAST, q.version_no DESC LIMIT 1) AS quote_id
                                FROM venfit.rfq_vendor v
                                WHERE v.rfq_id = ? AND v.tenant_id = ? AND EXISTS (SELECT 1 FROM venfit.quote q WHERE q.rfq_vendor_id = v.rfq_vendor_id)
                                ORDER BY v.selected_at, v.vendor_id\
                                """)
                .params(rfqId, support.tenantId())
                .query(UUID.class)
                .list()
                .stream()
                .map(id -> detail(id, false))
                .toList();
    }

    /** U-128: 순서가 불분명한 업체의 최신 견적을 담당자가 확정한다. */
    @Transactional
    public ConfirmLatestQuoteResponse confirmLatestQuote(
            UUID rfqVendorId, ConfirmLatestQuoteRequest req) {
        CurrentUser buyer = support.requireBuyer();
        if (req == null || req.quoteId() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "확정할 견적 ID가 필요합니다.", List.of("quoteId"));
        }
        rejectNul(req.reason(), "reason");
        String reason =
                (req.reason() == null || req.reason().isBlank()) ? null : req.reason().trim();
        UUID tenantId = support.tenantId();

        UUID lineId =
                jdbc.sql(
                                """
                                SELECT r.purchase_request_line_id
                                FROM venfit.rfq_vendor rv
                                JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE rv.rfq_vendor_id = ? AND rv.tenant_id = ? AND pr.buyer_emp_no = ?\
                                """)
                        .params(rfqVendorId, tenantId, buyer.empNo())
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "견적요청 업체를 찾을 수 없습니다."));

        // 선정(Handoffs)과 같은 순서로 품목행을 먼저 잠근 뒤 업체를 잠근다.
        LineInfo line = support.lockLineForQuoteChange(lineId, buyer.empNo(), rfqVendorId);
        VendorLatest prevLatest =
                jdbc.sql(
                                """
                                SELECT latest_quote_id, status FROM venfit.rfq_vendor
                                WHERE rfq_vendor_id = ? AND tenant_id = ?
                                FOR UPDATE\
                                """)
                        .params(rfqVendorId, tenantId)
                        .query((rs, i) ->
                                new VendorLatest(
                                        rs.getObject("latest_quote_id", UUID.class),
                                        rs.getString("status")))
                        .single();
        if (isVendorIneligibleForEdit(prevLatest.status())) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "제외되거나 종료된 업체의 견적은 확정할 수 없습니다.");
        }

        QuoteTarget target = loadQuoteTarget(req.quoteId(), rfqVendorId, tenantId);
        if (isLateBlocked(target.lateDecision())) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "기한 후 반영 결정 대기 또는 거절된 견적은 최신 견적으로 확정할 수 없습니다.",
                    List.of("quoteId"));
        }

        boolean ambiguous = isVendorVersionAmbiguous(rfqVendorId);
        if (!ambiguous) {
            if (target.row().isLatest()
                    && target.row().quoteId().equals(prevLatest.latestQuoteId())
                    && hasLatestQuoteConfirmRecord(tenantId, target.row().quoteId())) {
                return new ConfirmLatestQuoteResponse(
                        rfqVendorId, target.row().quoteId(), target.row().status());
            }
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "최신 견적 확정이 필요한 업체가 아닙니다.");
        }

        String prevStatus = target.row().status();
        if (!"VERSION_CONFIRM_WAIT".equals(prevStatus)
                && !"VALID".equals(prevStatus)
                && !"INCOMPLETE".equals(prevStatus)) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "최신 견적으로 선택할 수 없는 상태입니다.", List.of("quoteId"));
        }

        // 같은 업체의 나머지 확인된 견적은 SUPERSEDED로 정리한다. 읽지 못한 견적도 담당자가 원문을 보고 정한 것이라 함께 정리하고, 기한 뒤 결정 대기와 아직
        // 읽는 중인 회신은 둔다.
        jdbc.sql(
                        """
                        UPDATE venfit.quote
                        SET is_latest = false,
                            status = CASE
                                WHEN (status IN ('VALID', 'VERSION_CONFIRM_WAIT', 'INCOMPLETE') OR\
                        """
                                + unreadable("quote")
                                + """
                                )
                                             AND (late_decision IS NULL OR late_decision = 'ACCEPTED')
                                        THEN 'SUPERSEDED'
                                        ELSE status
                                    END,
                                    updated_at = clock_timestamp()
                                WHERE rfq_vendor_id = ? AND quote_id <> ?
                                  AND (is_latest = true
                                       OR ((status IN ('VALID', 'VERSION_CONFIRM_WAIT', 'INCOMPLETE') OR\
                                """
                                + unreadable("quote")
                                + """
                                )
                                           AND (late_decision IS NULL OR late_decision = 'ACCEPTED')))\
                                """)
                .params(rfqVendorId, target.row().quoteId())
                .update();

        QuoteRow row = target.row();
        ValidityResult eval =
                evaluateValidity(
                        isItemMatched(row.itemMatch(), row.fieldStatus()),
                        row.quotedQty(),
                        row.uom(),
                        line.basisQty(),
                        line.basisUom(),
                        row.finalAmount(),
                        row.deliveryDate(),
                        row.leadTimeDays(),
                        row.leadTimeBasis(),
                        row.fieldStatus());
        String newStatus = eval.valid() ? "VALID" : "INCOMPLETE";

        jdbc.sql(
                        """
                        UPDATE venfit.quote
                        SET status = ?, is_latest = true, missing_fields = ?, updated_at = clock_timestamp()
                        WHERE quote_id = ? AND tenant_id = ?\
                        """)
                .params(
                        newStatus,
                        eval.missingFields().isEmpty()
                                ? null
                                : eval.missingFields().toArray(String[]::new),
                        row.quoteId(),
                        tenantId)
                .update();
        support.notifyValidation(row.quoteId(), tenantId);

        if (eval.valid()) {
            updateVendorForLatestValid(rfqVendorId, row.quoteId(), target.receivedAt());
        } else {
            jdbc.sql(
                            """
                            UPDATE venfit.rfq_vendor
                            SET latest_quote_id = ?,
                                status = CASE WHEN status IN ('REMOVED', 'ENDED', 'NEGOTIATING') THEN status ELSE 'QUOTE_REVIEW' END,
                                updated_at = now()
                            WHERE rfq_vendor_id = ?\
                            """)
                    .params(row.quoteId(), rfqVendorId)
                    .update();
        }

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", "LATEST_QUOTE_CONFIRMED");
        detail.put("rfq_vendor_id", rfqVendorId.toString());
        if (prevLatest.latestQuoteId() != null) {
            detail.put("prev_quote_id", prevLatest.latestQuoteId().toString());
        }
        detail.put("new_quote_id", row.quoteId().toString());
        if (reason != null) {
            detail.put("reason", reason);
        }
        support.appendWork(
                line.purchaseRequestId(),
                line.lineId(),
                "STATUS_CHANGED",
                "USER",
                buyer.empNo(),
                "QUOTE",
                row.quoteId(),
                prevStatus,
                newStatus,
                detail);

        tasks.enqueue(
                new Tasks.TaskCommand(
                        "USER_ACTION",
                        UUID.randomUUID().toString(),
                        "QUOTE_COMPARE",
                        line.lineId(),
                        buyer.empNo(),
                        Map.of(
                                "quoteId",
                                row.quoteId().toString(),
                                "rfqVendorId",
                                rfqVendorId.toString())));

        return new ConfirmLatestQuoteResponse(rfqVendorId, row.quoteId(), newStatus);
    }

    /** U-064: 기한 뒤에 온 견적을 반영할지 정한다. 업체를 선정하기 전까지 바꿀 수 있다. */
    @Transactional
    public LateDecisionResponse decideLate(UUID quoteId, String key, LateDecisionRequest req) {
        CurrentUser buyer = support.requireBuyer();
        QuoteLineRef ref = quoteLine(quoteId, buyer.empNo());
        if (req == null
                || !("ACCEPTED".equals(req.decision()) || "DECLINED".equals(req.decision()))) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "decision은 ACCEPTED 또는 DECLINED입니다.",
                    List.of("decision"));
        }
        if (req.reason() == null || req.reason().isBlank()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "사유를 입력해 주세요.");
        }
        rejectNul(req.reason(), "reason");
        UUID tenantId = support.tenantId();

        support.lockLine(ref.lineId(), buyer.empNo());
        var before = lateDecided(quoteId, key, req);
        if (before.isPresent()) {
            return before.get();
        }
        // ERP 전송이 끝난 뒤 온 견적은 선정한 뒤에도 반영을 정해야 재반영(U-066)할 수 있다. ERP로 보낸 뒤에는 바꾸지 않는다.
        boolean afterHandoff =
                jdbc.sql(
                                """
                                SELECT NOT EXISTS (SELECT 1 FROM venfit.handoff_receipt r WHERE r.quote_id = q.quote_id AND r.status NOT IN ('REJECTED', 'FAILED')) AND\
                                """
                                        + ReplyCollector.afterHandoff(
                                                "q.mail_message_id", "q.rfq_vendor_id")
                                        + "FROM venfit.quote q WHERE q.quote_id = ?")
                        .param(quoteId)
                        .query(Boolean.class)
                        .single();
        LineInfo line;
        if (afterHandoff) {
            line = support.lockLine(ref.lineId(), buyer.empNo());
            support.requireNotClosed(ref.lineId());
        } else {
            line = support.lockLineForQuoteChange(ref.lineId(), buyer.empNo());
        }
        String vendorStatus =
                jdbc.sql(
                                "SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = ? AND tenant_id = ? FOR UPDATE")
                        .params(ref.rfqVendorId(), tenantId)
                        .query(String.class)
                        .single();
        if (isVendorIneligibleForEdit(vendorStatus)) {
            throw new ApiException(
                    ErrorCode.VENDOR_NOT_ELIGIBLE, "제외되거나 종료된 업체의 견적은 반영을 정할 수 없습니다.");
        }
        QuoteTarget target = loadQuoteTarget(quoteId, ref.rfqVendorId(), tenantId);
        if (!quoteId.equals(currentOf(quoteId))) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "PDF를 바꿔 새 견적으로 대체된 견적입니다.");
        }
        String previous = target.lateDecision();
        if (previous == null) {
            throw new ApiException(ErrorCode.NOT_LATE, "회신 기한 안에 도착한 견적입니다.");
        }
        if (previous.equals(req.decision())) {
            return new LateDecisionResponse(
                    quoteId,
                    previous,
                    jdbc.sql("SELECT late_decided_by FROM venfit.quote WHERE quote_id = ?")
                            .param(quoteId)
                            .query(String.class)
                            .single());
        }

        OffsetDateTime decidedAt =
                jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
        jdbc.sql(
                        "UPDATE venfit.quote SET late_decision = ?, late_decided_by = ?, is_latest = false, updated_at = clock_timestamp() WHERE quote_id = ?")
                .params(req.decision(), buyer.empNo(), quoteId)
                .update();
        judge(quoteId, ref.rfqVendorId(), line);
        if ("ACCEPTED".equals(previous)) {
            restoreSuperseded(quoteId, ref.rfqVendorId(), line);
        }
        // 기다리던 견적을 거절하면 비교에서 빠진 그대로다.
        boolean affectsVendor = "ACCEPTED".equals(previous) || "ACCEPTED".equals(req.decision());
        if (affectsVendor) {
            refreshVendor(ref.rfqVendorId(), quoteId);
        }

        support.appendWork(
                line.purchaseRequestId(),
                line.lineId(),
                "STATUS_CHANGED",
                "USER",
                buyer.empNo(),
                "QUOTE",
                quoteId,
                target.row().status(),
                loadQuoteRow(quoteId, tenantId).status(),
                Map.of(
                        "action",
                        "LATE_DECIDED",
                        "late_decision",
                        req.decision(),
                        "previous_late_decision",
                        previous,
                        "decided_at",
                        decidedAt.toString(),
                        "request_key",
                        key,
                        "reason",
                        req.reason()));
        if (affectsVendor && !afterHandoff) {
            tasks.enqueue(
                    new Tasks.TaskCommand(
                            "USER_ACTION",
                            key,
                            "QUOTE_COMPARE",
                            line.lineId(),
                            buyer.empNo(),
                            Map.of(
                                    "quoteId",
                                    quoteId.toString(),
                                    "rfqVendorId",
                                    ref.rfqVendorId().toString())));
        }
        return new LateDecisionResponse(quoteId, req.decision(), buyer.empNo());
    }

    /** 같은 키로 이미 정한 결과. 그 뒤에 결정을 바꿨어도 처음 결과를 준다. */
    private Optional<LateDecisionResponse> lateDecided(
            UUID quoteId, String key, LateDecisionRequest req) {
        return jdbc.sql(
                        """
                        SELECT target_id, actor, detail ->> 'late_decision' AS decision, detail ->> 'reason' AS reason FROM venfit.work_record
                        WHERE tenant_id = ? AND kind = 'STATUS_CHANGED' AND target_type = 'QUOTE' AND detail ->> 'action' = 'LATE_DECIDED' AND detail ->> 'request_key' = ?\
                        """)
                .params(support.tenantId(), key)
                .query((rs, i) -> {
                    if (!quoteId.equals(rs.getObject("target_id", UUID.class))
                            || !req.decision().equals(rs.getString("decision"))
                            || !req.reason().equals(rs.getString("reason"))) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 결정을 했습니다.");
                    }
                    return new LateDecisionResponse(quoteId, req.decision(), rs.getString("actor"));
                })
                .optional();
    }

    /** 저장된 값으로 유효와 최신을 다시 정한다. 아직 추출하지 않은 견적은 추출할 때 정한다. */
    private void judge(UUID quoteId, UUID rfqVendorId, LineInfo line) {
        QuoteTarget target = loadQuoteTarget(quoteId, rfqVendorId, support.tenantId());
        QuoteRow row = target.row();
        if (!isExtracted(row.status())) {
            return;
        }
        ValidityResult eval =
                evaluateValidity(
                        isItemMatched(row.itemMatch(), row.fieldStatus()),
                        row.quotedQty(),
                        row.uom(),
                        line.basisQty(),
                        line.basisUom(),
                        row.finalAmount(),
                        row.deliveryDate(),
                        row.leadTimeDays(),
                        row.leadTimeBasis(),
                        row.fieldStatus());
        LatestDecision decision =
                decideLatestStatus(
                        quoteId,
                        rfqVendorId,
                        target.receivedAt(),
                        isLateBlocked(target.lateDecision()),
                        eval.valid(),
                        row.isLatest());
        jdbc.sql(
                        "UPDATE venfit.quote SET status = ?, is_latest = ?, missing_fields = ?, updated_at = clock_timestamp() WHERE quote_id = ?")
                .params(
                        decision.status(),
                        decision.isLatest(),
                        eval.missingFields().isEmpty()
                                ? null
                                : eval.missingFields().toArray(String[]::new),
                        quoteId)
                .update();
        if (!row.status().equals(decision.status())) {
            support.notifyValidation(quoteId, support.tenantId());
        }
    }

    /** 같은 회신에서 PDF만 바꾼 견적판 모두. 반영 결정은 앞 판에 기록돼 있을 수 있다. */
    private static final String SAME_REPLY =
            """
            SELECT s.quote_id FROM venfit.quote s JOIN venfit.quote t ON t.rfq_vendor_id = s.rfq_vendor_id AND t.mail_message_id = s.mail_message_id
            WHERE t.quote_id = ?\
            """;

    /** 반영한 뒤에 밀려난 견적. 반영하기 전에 이미 밀려나 있던 것은 빼서 담당자의 확정(U-128)을 지킨다. */
    private static final String DISPLACED =
            " NOT"
                    + QuoteComparisons.replaced("q")
                    + """
                    AND q.rfq_vendor_id = ? AND q.quote_id <> ? AND q.status = 'SUPERSEDED' AND (q.late_decision IS NULL OR q.late_decision = 'ACCEPTED')
                    AND q.updated_at >= (SELECT max(CAST(w.detail ->> 'decided_at' AS timestamptz)) FROM venfit.work_record w
                                         WHERE w.tenant_id = q.tenant_id AND w.target_type = 'QUOTE' AND w.target_id IN (\
                    """
                    + SAME_REPLY
                    + """
                    ) AND w.detail ->> 'action' = 'LATE_DECIDED' AND w.detail ->> 'late_decision' = 'ACCEPTED')\
                    """;

    /** 반영을 취소한 견적이 최신이었으면 그 견적에 밀려난 것을 받은 순서대로 다시 판정한다. */
    private void restoreSuperseded(UUID quoteId, UUID rfqVendorId, LineInfo line) {
        if (jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM venfit.quote WHERE rfq_vendor_id = ? AND is_latest)")
                .param(rfqVendorId)
                .query(Boolean.class)
                .single()) {
            // 뒤에 반영한 견적이 최신이면 그것까지 취소할 때 되살린다. 그사이 담당자가 최신을 확정했으면 되살리지 않는다.
            jdbc.sql(
                            "UPDATE venfit.quote q SET updated_at = clock_timestamp() WHERE "
                                    + DISPLACED
                                    + """
                                    AND NOT EXISTS (SELECT 1 FROM venfit.work_record c WHERE c.tenant_id = q.tenant_id AND c.target_type = 'QUOTE'
                                                    AND c.detail ->> 'action' = 'LATEST_QUOTE_CONFIRMED' AND c.detail ->> 'rfq_vendor_id' = q.rfq_vendor_id::text
                                                    AND c.created_at >= (SELECT max(CAST(w.detail ->> 'decided_at' AS timestamptz)) FROM venfit.work_record w
                                                                         WHERE w.tenant_id = q.tenant_id AND w.target_type = 'QUOTE' AND w.target_id IN (\
                                    """
                                    + SAME_REPLY
                                    + """
                                    ) AND w.detail ->> 'late_decision' = 'ACCEPTED'))\
                                    """)
                    .params(rfqVendorId, quoteId, quoteId, quoteId)
                    .update();
            return;
        }
        jdbc.sql(
                        "SELECT q.quote_id FROM venfit.quote q JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id WHERE "
                                + DISPLACED
                                + " ORDER BY m.received_at, q.version_no")
                .params(rfqVendorId, quoteId, quoteId)
                .query(UUID.class)
                .list()
                .forEach(id -> judge(id, rfqVendorId, line));
        // 담당자가 확정한 견적까지 취소해 최신이 없으면 지킬 확정도 없다. 밀려나 있던 것을 모두 다시 판정한다.
        jdbc.sql(
                        """
                        SELECT q.quote_id FROM venfit.quote q JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                        WHERE q.rfq_vendor_id = ? AND q.status = 'SUPERSEDED' AND (q.late_decision IS NULL OR q.late_decision = 'ACCEPTED')
                          AND NOT\
                        """
                                + QuoteComparisons.replaced("q")
                                + """
                                  AND NOT EXISTS (SELECT 1 FROM venfit.quote c WHERE c.rfq_vendor_id = q.rfq_vendor_id AND c.is_latest)
                                ORDER BY m.received_at, q.version_no\
                                """)
                .param(rfqVendorId)
                .query(UUID.class)
                .list()
                .forEach(id -> judge(id, rfqVendorId, line));
    }

    /** 지금 최신 견적에 맞춰 업체의 견적 참조와 상태를 고친다. */
    private void refreshVendor(UUID rfqVendorId, UUID decidedQuoteId) {
        jdbc.sql(
                        """
                        UPDATE venfit.rfq_vendor v SET first_valid_quote_id = (
                            SELECT f.quote_id FROM venfit.quote f JOIN venfit.mail_message m ON m.mail_message_id = f.mail_message_id
                            WHERE f.rfq_vendor_id = v.rfq_vendor_id AND f.status IN ('VALID', 'SUPERSEDED') AND f.missing_fields IS NULL AND f.final_amount IS NOT NULL
                              AND NOT\
                        """
                                + QuoteComparisons.replaced("f")
                                + """

                                      AND (f.late_decision IS NULL OR f.late_decision = 'ACCEPTED')
                                    ORDER BY m.received_at, f.version_no LIMIT 1) FROM venfit.quote q
                                WHERE v.rfq_vendor_id = ? AND q.quote_id = ? AND v.first_valid_quote_id = q.quote_id AND (q.late_decision = 'DECLINED' OR\
                                """
                                + QuoteComparisons.replaced("q")
                                + ")")
                .params(rfqVendorId, decidedQuoteId)
                .update();
        LatestQuote valid =
                jdbc.sql(
                                """
                                SELECT q.quote_id, m.received_at FROM venfit.quote q JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                                WHERE q.rfq_vendor_id = ? AND q.is_latest AND q.status = 'VALID'\
                                """)
                        .param(rfqVendorId)
                        .query(LatestQuote.class)
                        .optional()
                        .orElse(null);
        if (valid != null) {
            updateVendorForLatestValid(rfqVendorId, valid.quoteId(), valid.receivedAt());
            return;
        }
        jdbc.sql(
                        """
                        UPDATE venfit.rfq_vendor v
                        SET latest_quote_id = (SELECT q.quote_id FROM venfit.quote q WHERE q.rfq_vendor_id = v.rfq_vendor_id AND q.is_latest),
                            status = CASE WHEN v.status IN ('REMOVED', 'ENDED', 'NEGOTIATING') THEN v.status
                                          WHEN EXISTS (SELECT 1 FROM venfit.quote q WHERE q.rfq_vendor_id = v.rfq_vendor_id AND q.status IN ('VALID', 'INCOMPLETE', 'VERSION_CONFIRM_WAIT')
                                                       AND (q.late_decision IS NULL OR q.late_decision = 'ACCEPTED')) THEN 'QUOTE_REVIEW'
                                          ELSE 'REPLIED_NO_QUOTE' END,
                            updated_at = now()
                        WHERE v.rfq_vendor_id = ?\
                        """)
                .param(rfqVendorId)
                .update();
    }

    private QuoteLineRef quoteLine(UUID quoteId, String buyerEmpNo) {
        return jdbc.sql(
                        """
                        SELECT q.rfq_vendor_id, r.purchase_request_line_id
                        FROM venfit.quote q
                        JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = q.rfq_vendor_id
                        JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                        JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                        WHERE q.quote_id = ? AND q.tenant_id = ? AND pr.buyer_emp_no = ?\
                        """)
                .params(quoteId, support.tenantId(), buyerEmpNo)
                .query((rs, i) ->
                        new QuoteLineRef(
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getObject("purchase_request_line_id", UUID.class)))
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "견적을 찾을 수 없습니다."));
    }

    /** 같은 회신에서 PDF를 바꿔 만든 것까지 통틀어 지금 쓰는 견적판. */
    private UUID currentOf(UUID quoteId) {
        return jdbc.sql(SAME_REPLY + " ORDER BY s.version_no DESC LIMIT 1")
                .param(quoteId)
                .query(UUID.class)
                .single();
    }

    /** 대체된 견적의 추출 작업이 다시 오면 앞 PDF의 값을 지금 값처럼 주지 않는다. */
    private void rejectReplaced(UUID quoteId) {
        if (!quoteId.equals(currentOf(quoteId))) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "PDF를 바꿔 새 견적으로 대체된 견적입니다.");
        }
    }

    /** PDF가 여러 개인 회신에서 견적서를 고른다. 이미 읽은 견적의 PDF를 바꾸면 읽은 값은 앞 견적판에 남기고, 새 견적판을 만들어 추출하게 한다. */
    @Transactional
    public SourceSelectionResponse selectSource(UUID quoteId, SourceSelectionRequest req) {
        CurrentUser buyer = support.requireBuyer();
        UUID tenantId = support.tenantId();
        QuoteLineRef ref = quoteLine(quoteId, buyer.empNo());
        if (req == null || req.rawDocId() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "견적서로 쓸 PDF가 필요합니다.", List.of("rawDocId"));
        }

        // 선정(Handoffs)과 같은 순서로 품목행을 먼저 잠근 뒤 업체를 잠근다.
        LineInfo line =
                support.lockLineForQuoteChange(ref.lineId(), buyer.empNo(), ref.rfqVendorId());
        String vendorStatus =
                jdbc.sql(
                                "SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = ? AND tenant_id = ? FOR UPDATE")
                        .params(ref.rfqVendorId(), tenantId)
                        .query(String.class)
                        .single();
        if (isVendorIneligibleForEdit(vendorStatus)) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "제외되거나 종료된 업체의 견적서는 고를 수 없습니다.");
        }
        Source source = loadSource(quoteId, tenantId);
        if (source.pdfs().stream().noneMatch(a -> req.rawDocId().equals(rawDocId(a)))) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "이 회신에 붙은 허용된 PDF만 고를 수 있습니다.",
                    List.of("rawDocId"));
        }
        QuoteTarget target = loadQuoteTarget(quoteId, ref.rfqVendorId(), tenantId);
        String previousStatus = target.row().status();
        UUID current = currentOf(quoteId);
        if (!quoteId.equals(current)) {
            // 응답을 받지 못해 같은 요청을 다시 보냈으면 그때 만든 견적판을 준다.
            if (req.rawDocId().equals(loadSource(current, tenantId).rawDocId())) {
                return new SourceSelectionResponse(
                        current, req.rawDocId(), loadQuoteRow(current, tenantId).status());
            }
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "PDF를 바꿔 새 견적으로 대체된 견적입니다. 새 견적에서 골라 주세요.");
        }
        // 읽지 못한 견적은 같은 PDF로도 다시 읽게 한다.
        if (req.rawDocId().equals(source.rawDocId()) && !"EXTRACT_FAILED".equals(previousStatus)) {
            return new SourceSelectionResponse(quoteId, source.rawDocId(), previousStatus);
        }
        if ("SUPERSEDED".equals(previousStatus)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "뒤에 온 견적으로 바뀐 견적의 PDF는 바꿀 수 없습니다.");
        }
        // 값을 쓰지 않고 보류로만 올라간 최종 검토는 막지 않는다.
        if (jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.quote_comparison_row r JOIN venfit.quote_comparison c ON c.quote_comparison_id = r.quote_comparison_id
                                       WHERE r.quote_id = ? AND c.kind = 'FINAL_REVIEW' AND r.inclusion IN ('INCLUDED', 'REFERENCE_ONLY'))
                            OR EXISTS (SELECT 1 FROM venfit.handoff_receipt WHERE quote_id = ?)\
                        """)
                .params(quoteId, quoteId)
                .query(Boolean.class)
                .single()) {
            throw new ApiException(
                    ErrorCode.SOURCE_SELECTION_LOCKED, "최종 검토나 ERP 전송에 쓰인 견적의 PDF는 바꿀 수 없습니다.");
        }

        // 읽은 값이 있으면 값, 담당자의 보완, 근거와 원문 위치를 앞 견적판에 그대로 남긴다.
        boolean replaces = isExtracted(previousStatus);
        UUID selected = quoteId;
        if (replaces) {
            jdbc.sql(
                            "UPDATE venfit.quote SET status = 'SUPERSEDED', is_latest = false, updated_at = clock_timestamp() WHERE quote_id = ?")
                    .param(quoteId)
                    .update();
            selected =
                    jdbc.sql(
                                    """
                                    INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, prev_quote_id, relation, mail_message_id, raw_doc_id, convert_status,
                                        source_locations, field_status, status, is_latest, late_decision, late_decided_by, created_at, updated_at)
                                    SELECT tenant_id, rfq_vendor_id, (SELECT max(v.version_no) + 1 FROM venfit.quote v WHERE v.rfq_vendor_id = q.rfq_vendor_id), quote_id, relation,
                                        mail_message_id, ?, 'PENDING', '{}'::jsonb, '{}'::jsonb, 'REVIEWING', false, late_decision, late_decided_by, clock_timestamp(), clock_timestamp()
                                    FROM venfit.quote q WHERE q.quote_id = ?
                                    RETURNING quote_id\
                                    """)
                            .params(req.rawDocId(), quoteId)
                            .query(UUID.class)
                            .single();
        } else {
            jdbc.sql(
                            """
                            UPDATE venfit.quote SET raw_doc_id = ?, md_raw_doc_id = NULL, convert_status = 'PENDING', status = 'REVIEWING', updated_at = clock_timestamp()
                            WHERE quote_id = ?\
                            """)
                    .params(req.rawDocId(), quoteId)
                    .update();
        }
        if (target.row().isLatest()) {
            restoreSuperseded(quoteId, ref.rfqVendorId(), line);
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", "SOURCE_SELECTED");
        detail.put("raw_doc_id", req.rawDocId().toString());
        if (source.rawDocId() != null) {
            detail.put("previous_raw_doc_id", source.rawDocId().toString());
        }
        if (replaces) {
            detail.put("prev_quote_id", quoteId.toString());
        }
        support.appendWork(
                line.purchaseRequestId(),
                line.lineId(),
                "STATUS_CHANGED",
                "USER",
                buyer.empNo(),
                "QUOTE",
                selected,
                previousStatus,
                "REVIEWING",
                detail);
        enqueueExtract(
                "USER_ACTION",
                UUID.randomUUID().toString(),
                selected,
                req.rawDocId(),
                line.lineId(),
                buyer.empNo());
        if (replaces && !isLateBlocked(target.lateDecision())) {
            refreshVendor(ref.rfqVendorId(), quoteId);
            tasks.enqueue(
                    new Tasks.TaskCommand(
                            "USER_ACTION",
                            UUID.randomUUID().toString(),
                            "QUOTE_COMPARE",
                            line.lineId(),
                            buyer.empNo(),
                            Map.of(
                                    "quoteId",
                                    selected.toString(),
                                    "rfqVendorId",
                                    ref.rfqVendorId().toString())));
        }
        return new SourceSelectionResponse(selected, req.rawDocId(), "REVIEWING");
    }

    /** U-127: 견적 값 불일치 표시(MISMATCH) 및 근거와 함께 보완(BUYER_CONFIRMED). */
    @Transactional
    public PatchFieldsResponse patchFields(UUID quoteId, PatchFieldsRequest req) {
        CurrentUser buyer = support.requireBuyer();
        List<ValidatedPatch> patches = validateFieldPatches(req);
        UUID tenantId = support.tenantId();

        QuoteLineRef ref = quoteLine(quoteId, buyer.empNo());

        // 선정(Handoffs)과 같은 순서로 품목행을 먼저 잠근 뒤 업체를 잠근다.
        LineInfo line =
                support.lockLineForQuoteChange(ref.lineId(), buyer.empNo(), ref.rfqVendorId());
        String vendorStatus =
                jdbc.sql(
                                "SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = ? AND tenant_id = ? FOR UPDATE")
                        .params(ref.rfqVendorId(), tenantId)
                        .query(String.class)
                        .single();
        if (isVendorIneligibleForEdit(vendorStatus)) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "제외되거나 종료된 업체의 견적은 수정할 수 없습니다.");
        }
        if (jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM venfit.handoff_receipt WHERE quote_id = ? AND status NOT IN ('REJECTED', 'FAILED'))")
                .param(quoteId)
                .query(Boolean.class)
                .single()) {
            throw new ApiException(ErrorCode.ALREADY_SELECTED, "선정하고 ERP로 보낸 견적의 값은 바꿀 수 없습니다.");
        }

        QuoteTarget target = loadQuoteTarget(quoteId, ref.rfqVendorId(), tenantId);
        QuoteRow row = target.row();
        // 본문만 있는 견적은 다시 고를 PDF가 없으므로, 읽지 못했으면 담당자가 원문을 보고 값을 채운다.
        boolean unreadMail =
                "EXTRACT_FAILED".equals(row.status())
                        && patches.stream().allMatch(p -> "BUYER_CONFIRMED".equals(p.status()))
                        && isMailOnly(loadSource(quoteId, tenantId));
        if (!isExtracted(row.status()) && !unreadMail || "SUPERSEDED".equals(row.status())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "값을 보완하거나 불일치로 표시할 수 없는 견적 상태입니다.");
        }

        String vendorQuoteNo = row.vendorQuoteNo();
        String rawItemText = row.rawItemText();
        BigDecimal quotedQty = row.quotedQty();
        String uom = row.uom();
        BigDecimal finalAmount = row.finalAmount();
        BigDecimal unitPrice = row.unitPrice();
        LocalDate deliveryDate = row.deliveryDate();
        Integer leadTimeDays = row.leadTimeDays();
        String leadTimeBasis = row.leadTimeBasis();
        String deliveryRaw = row.deliveryRaw();
        BigDecimal moq = row.moq();
        String priceTerms = row.priceTerms();
        String paymentTerms = row.paymentTerms();
        LocalDate validUntil = row.validUntil();
        Object itemMatch = row.itemMatch();
        Map<String, Object> fieldStatus = new LinkedHashMap<>(row.fieldStatus());

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        boolean anyValueChanged = false;
        boolean anyMetaChanged = false;
        ValidatedPatch itemMatchPatch = null;

        for (ValidatedPatch p : patches) {
            Object existingEntry = fieldStatus.get(p.name());
            Object originalPrevious =
                    (existingEntry instanceof Map<?, ?> m && m.containsKey("previous"))
                            ? m.get("previous")
                            : existingEntry;

            boolean sameStatusAndEvidence =
                    existingEntry instanceof Map<?, ?> m
                            && Objects.equals(m.get("status"), p.status())
                            && Objects.equals(m.get("evidence"), p.evidence())
                            && Objects.equals(m.get("value"), p.formattedValue());
            if (!sameStatusAndEvidence) {
                anyMetaChanged = true;
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("status", p.status());
            if ("BUYER_CONFIRMED".equals(p.status())) {
                entry.put("value", p.formattedValue());
            }
            entry.put("evidence", p.evidence());
            entry.put("by", buyer.empNo());
            entry.put("at", now.toString());
            entry.put("previous", originalPrevious);
            fieldStatus.put(p.name(), entry);

            boolean confirmed = "BUYER_CONFIRMED".equals(p.status());
            switch (p.name()) {
                case "vendorQuoteNo" -> {
                    String next = confirmed ? (String) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(vendorQuoteNo, next);
                    vendorQuoteNo = next;
                }
                case "rawItemText" -> {
                    String next = confirmed ? (String) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(rawItemText, next);
                    rawItemText = next;
                }
                case "quotedQty" -> {
                    BigDecimal next = confirmed ? (BigDecimal) p.parsedValue() : null;
                    anyValueChanged |= !sameDecimal(quotedQty, next);
                    quotedQty = next;
                }
                case "uom" -> {
                    String next = confirmed ? (String) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(uom, next);
                    uom = next;
                }
                case "finalAmount" -> {
                    BigDecimal next = confirmed ? (BigDecimal) p.parsedValue() : null;
                    anyValueChanged |= !sameDecimal(finalAmount, next);
                    finalAmount = next;
                }
                case "unitPrice" -> {
                    BigDecimal next = confirmed ? (BigDecimal) p.parsedValue() : null;
                    anyValueChanged |= !sameDecimal(unitPrice, next);
                    unitPrice = next;
                }
                case "deliveryDate" -> {
                    LocalDate next = confirmed ? (LocalDate) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(deliveryDate, next);
                    deliveryDate = next;
                }
                case "leadTimeDays" -> {
                    Integer next = confirmed ? (Integer) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(leadTimeDays, next);
                    leadTimeDays = next;
                }
                case "leadTimeBasis" -> {
                    String next = confirmed ? (String) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(leadTimeBasis, next);
                    leadTimeBasis = next;
                }
                case "deliveryRaw" -> {
                    String next = confirmed ? (String) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(deliveryRaw, next);
                    deliveryRaw = next;
                }
                case "moq" -> {
                    BigDecimal next = confirmed ? (BigDecimal) p.parsedValue() : null;
                    anyValueChanged |= !sameDecimal(moq, next);
                    moq = next;
                }
                case "priceTerms" -> {
                    String next = confirmed ? (String) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(priceTerms, next);
                    priceTerms = next;
                }
                case "paymentTerms" -> {
                    String next = confirmed ? (String) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(paymentTerms, next);
                    paymentTerms = next;
                }
                case "validUntil" -> {
                    LocalDate next = confirmed ? (LocalDate) p.parsedValue() : null;
                    anyValueChanged |= !Objects.equals(validUntil, next);
                    validUntil = next;
                }
                case "itemMatch" -> itemMatchPatch = p;
                default ->
                        throw new ApiException(
                                ErrorCode.VALIDATION_FAILED, "알 수 없는 견적 항목입니다.", List.of("name"));
            }
        }

        // rawItemText와 itemMatch가 함께 올 때 순서에 무관하게 처리한다. rawItemText만 다른 글자로 바뀌면 T-16 규칙으로
        // item_match를 다시 정한다.
        boolean wasItemMatched = isItemMatched(row.itemMatch(), row.fieldStatus());
        if (itemMatchPatch != null) {
            if ("BUYER_CONFIRMED".equals(itemMatchPatch.status())) {
                Map<String, Object> nextMap = new LinkedHashMap<>();
                if (line.itemName() != null) {
                    nextMap.put("requestedItem", line.itemName());
                } else if (itemMatch instanceof Map<?, ?> oldMap
                        && oldMap.get("requestedItem") != null) {
                    nextMap.put("requestedItem", oldMap.get("requestedItem"));
                }
                if (rawItemText != null) {
                    nextMap.put("rawItemText", rawItemText);
                }
                nextMap.put("matched", true);
                nextMap.put("status", "BUYER_CONFIRMED");
                if (itemMatch instanceof Map<?, ?> oldMap
                        && Boolean.FALSE.equals(oldMap.get("extractorMatched"))) {
                    nextMap.put("extractorMatched", false);
                }
                itemMatch = nextMap;
                anyValueChanged |= !wasItemMatched;
            } else {
                // 추출기의 판단과 요청 품목은 남기고 일치만 푼다
                Map<String, Object> nextMap = new LinkedHashMap<>();
                if (itemMatch instanceof Map<?, ?> oldMap) {
                    oldMap.forEach((k, v) -> nextMap.put(String.valueOf(k), v));
                }
                nextMap.put("matched", false);
                nextMap.put("status", "UNMATCHED");
                itemMatch = nextMap;
                anyValueChanged |= wasItemMatched;
            }
        } else if (!Objects.equals(rawItemText, row.rawItemText())
                || patches.stream()
                        .anyMatch(p ->
                                "rawItemText".equals(p.name())
                                        && !"BUYER_CONFIRMED".equals(p.status()))) {
            // 추출기가 다른 품목이라고 한 견적은 품목명을 고쳐도 담당자가 itemMatch를 확인해야 일치다.
            boolean rejected =
                    itemMatch instanceof Map<?, ?> m
                            && Boolean.FALSE.equals(m.get("extractorMatched"));
            boolean matched =
                    !rejected
                            && !isMismatch(fieldStatus, "itemMatch")
                            && evaluateItemMatch(
                                    rawItemText,
                                    line.itemName(),
                                    line.erpItemCode(),
                                    line.specs(),
                                    null,
                                    null);
            Map<String, Object> nextMap = new LinkedHashMap<>();
            nextMap.put("matched", matched);
            nextMap.put(
                    "status",
                    rawItemText == null ? "UNVERIFIED" : (matched ? "MATCHED" : "UNMATCHED"));
            if (line.itemName() != null) {
                nextMap.put("requestedItem", line.itemName());
            }
            if (rawItemText != null) {
                nextMap.put("rawItemText", rawItemText);
            }
            if (rejected) {
                nextMap.put("extractorMatched", false);
            }
            if (!matched && isBuyerConfirmed(fieldStatus, "itemMatch")) {
                fieldStatus.remove("itemMatch");
            }
            itemMatch = nextMap;
        }

        // 납기는 날짜와 일수(기준 포함) 중 담당자가 확인한 쪽이 우선이다. 한쪽만 확인하면 다른 쪽 열을 비우고 비운 값은 field_status에 남긴다. 일수 없이
        // 기준만 확인하면 날짜를 그대로 둔다.
        boolean confirmedDate =
                patches.stream()
                        .anyMatch(p ->
                                "BUYER_CONFIRMED".equals(p.status())
                                        && "deliveryDate".equals(p.name()));
        boolean confirmedLead =
                patches.stream()
                        .anyMatch(p ->
                                "BUYER_CONFIRMED".equals(p.status())
                                        && ("leadTimeDays".equals(p.name())
                                                || "leadTimeBasis".equals(p.name())));
        if (confirmedDate && !confirmedLead) {
            if (leadTimeDays != null || leadTimeBasis != null) {
                anyValueChanged = true;
            }
            if (leadTimeDays != null) {
                putCleared(fieldStatus, "leadTimeDays", leadTimeDays);
            }
            if (leadTimeBasis != null) {
                putCleared(fieldStatus, "leadTimeBasis", leadTimeBasis);
            }
            leadTimeDays = null;
            leadTimeBasis = null;
        } else if (confirmedLead
                && leadTimeDays != null
                && !confirmedDate
                && deliveryDate != null) {
            anyValueChanged = true;
            putCleared(fieldStatus, "deliveryDate", deliveryDate);
            deliveryDate = null;
        }

        ValidityResult eval =
                evaluateValidity(
                        isItemMatched(itemMatch, fieldStatus),
                        quotedQty,
                        uom,
                        line.basisQty(),
                        line.basisUom(),
                        finalAmount,
                        deliveryDate,
                        leadTimeDays,
                        leadTimeBasis,
                        fieldStatus);

        boolean lateBlocked = isLateBlocked(target.lateDecision());
        LatestDecision decision =
                decideLatestStatus(
                        quoteId,
                        ref.rfqVendorId(),
                        target.receivedAt(),
                        lateBlocked,
                        eval.valid(),
                        row.isLatest());

        boolean validChanged = "VALID".equals(row.status()) != "VALID".equals(decision.status());
        if (!anyValueChanged
                && !anyMetaChanged
                && !validChanged
                && Objects.equals(row.status(), decision.status())) {
            return new PatchFieldsResponse(
                    quoteId, row.fieldStatus(), row.missingFields(), row.status());
        }

        jdbc.sql(
                        """
                        UPDATE venfit.quote
                        SET vendor_quote_no = ?, raw_item_text = ?, item_match = ?::jsonb,
                            quoted_qty = ?, uom = ?, final_amount = ?, unit_price = ?,
                            delivery_date = ?, lead_time_days = ?, lead_time_basis = ?, delivery_raw = ?,
                            moq = ?, price_terms = ?, payment_terms = ?, valid_until = ?,
                            field_status = ?::jsonb, missing_fields = ?,
                            status = ?, is_latest = ?, updated_at = clock_timestamp()
                        WHERE quote_id = ? AND tenant_id = ?\
                        """)
                .params(
                        vendorQuoteNo,
                        rawItemText,
                        support.toJson(itemMatch),
                        quotedQty,
                        uom,
                        finalAmount,
                        unitPrice,
                        deliveryDate,
                        leadTimeDays,
                        leadTimeBasis,
                        deliveryRaw,
                        moq,
                        priceTerms,
                        paymentTerms,
                        validUntil,
                        support.toJson(fieldStatus),
                        eval.missingFields().isEmpty()
                                ? null
                                : eval.missingFields().toArray(String[]::new),
                        decision.status(),
                        decision.isLatest(),
                        quoteId,
                        tenantId)
                .update();

        if (decision.updateVendorAsLatest()) {
            updateVendorForLatestValid(ref.rfqVendorId(), quoteId, target.receivedAt());
        } else if (decision.markVendorReview()) {
            markVendorReview(ref.rfqVendorId());
        }

        // 업무 기록에는 바꾼 필드 이름과 상태만 남긴다(값·근거 원문 금지).
        List<Map<String, String>> changedFields = new ArrayList<>(patches.size());
        for (ValidatedPatch p : patches) {
            changedFields.add(Map.of("name", p.name(), "status", p.status()));
        }
        Map<String, Object> workDetail = new LinkedHashMap<>();
        workDetail.put("action", "FIELDS_UPDATED");
        workDetail.put("fields", changedFields);
        support.appendWork(
                line.purchaseRequestId(),
                line.lineId(),
                "STATUS_CHANGED",
                "USER",
                buyer.empNo(),
                "QUOTE",
                quoteId,
                row.status(),
                decision.status(),
                workDetail);
        support.notifyValidation(quoteId, tenantId);

        if (validChanged || anyValueChanged) {
            tasks.enqueue(
                    new Tasks.TaskCommand(
                            "USER_ACTION",
                            UUID.randomUUID().toString(),
                            "QUOTE_COMPARE",
                            line.lineId(),
                            buyer.empNo(),
                            Map.of(
                                    "quoteId",
                                    quoteId.toString(),
                                    "rfqVendorId",
                                    ref.rfqVendorId().toString())));
        }

        return new PatchFieldsResponse(
                quoteId, fieldStatus, eval.missingFields(), decision.status());
    }

    private static List<ValidatedPatch> validateFieldPatches(PatchFieldsRequest req) {
        if (req == null || req.fields() == null || req.fields().isEmpty()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "수정할 견적 항목이 필요합니다.", List.of("fields"));
        }
        Set<String> seen = new HashSet<>();
        List<ValidatedPatch> out = new ArrayList<>(req.fields().size());
        for (FieldPatch item : req.fields()) {
            if (item == null || item.name() == null || !PATCHABLE_FIELDS.contains(item.name())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED, "알 수 없는 견적 항목입니다.", List.of("name"));
            }
            rejectNul(item.name(), "name");
            rejectNul(item.status(), "status");
            if (!seen.add(item.name())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED, "같은 항목을 중복해서 보낼 수 없습니다.", List.of("name"));
            }
            if (!"MISMATCH".equals(item.status()) && !"BUYER_CONFIRMED".equals(item.status())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED, "허용되지 않는 상태입니다.", List.of("status"));
            }
            rejectNul(item.evidence(), "evidence");
            if (item.evidence() == null || item.evidence().isBlank()) {
                throw new ApiException(
                        ErrorCode.EVIDENCE_REQUIRED, "근거가 필요합니다.", List.of(item.name()));
            }
            String evidence = item.evidence().trim();
            if (evidence.length() > 1000) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED, "근거는 최대 1,000자입니다.", List.of("evidence"));
            }
            if ("MISMATCH".equals(item.status())) {
                if (item.value() != null) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "불일치 표시에는 값을 함께 보낼 수 없습니다.",
                            List.of("value"));
                }
                out.add(new ValidatedPatch(item.name(), "MISMATCH", null, null, evidence));
                continue;
            }
            if (item.value() instanceof String s) {
                rejectNul(s, "value");
            }
            if (item.value() == null || (item.value() instanceof String s && s.isBlank())) {
                throw new ApiException(
                        ErrorCode.EVIDENCE_REQUIRED, "확정 값과 근거가 모두 필요합니다.", List.of(item.name()));
            }
            ParsedValue parsed = parseConfirmedFieldValue(item.name(), item.value());
            out.add(
                    new ValidatedPatch(
                            item.name(),
                            "BUYER_CONFIRMED",
                            parsed.value(),
                            parsed.formatted(),
                            evidence));
        }
        return out;
    }

    private static ParsedValue parseConfirmedFieldValue(String name, Object raw) {
        return switch (name) {
            case "itemMatch" -> {
                if (!Boolean.TRUE.equals(raw)) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "itemMatch 값은 true만 허용됩니다.",
                            List.of("value"));
                }
                yield new ParsedValue(Boolean.TRUE, Boolean.TRUE);
            }
            case "finalAmount" -> {
                BigDecimal val = tryParseWonAmount(raw, false);
                if (val == null) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "원화 최종 금액 형식이 올바르지 않습니다.",
                            List.of("value"));
                }
                yield new ParsedValue(val, QuoteSupport.money(val));
            }
            case "unitPrice" -> {
                BigDecimal val = tryParseWonAmount(raw, true);
                if (val == null) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED, "원화 단가 형식이 올바르지 않습니다.", List.of("value"));
                }
                yield new ParsedValue(val, QuoteSupport.money(val));
            }
            case "quotedQty", "moq" -> {
                BigDecimal val = tryParsePositiveQty(raw);
                if (val == null) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED, "수량 형식이 올바르지 않습니다.", List.of("value"));
                }
                yield new ParsedValue(val, QuoteSupport.qty(val));
            }
            case "leadTimeDays" -> {
                Integer val = tryParseLeadTimeDays(raw);
                if (val == null) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "납기 일수는 1~3650 사이의 정수여야 합니다.",
                            List.of("value"));
                }
                yield new ParsedValue(val, val);
            }
            case "leadTimeBasis" -> {
                if (!(raw instanceof String s)) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED, "납기 기준 형식이 올바르지 않습니다.", List.of("value"));
                }
                String trimmed = s.trim();
                if (!"BUSINESS_DAYS".equals(trimmed) && !"CALENDAR_DAYS".equals(trimmed)) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "납기 기준은 BUSINESS_DAYS 또는 CALENDAR_DAYS여야 합니다.",
                            List.of("value"));
                }
                yield new ParsedValue(trimmed, trimmed);
            }
            case "deliveryDate", "validUntil" -> {
                if (!(raw instanceof String s)) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED, "날짜 형식이 올바르지 않습니다.", List.of("value"));
                }
                LocalDate d = tryParseDateInRange(s);
                if (d == null) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "날짜는 2000-01-01~2100-12-31 범위의 YYYY-MM-DD 형식이어야 합니다.",
                            List.of("value"));
                }
                yield new ParsedValue(d, d.toString());
            }
            default -> {
                if (!(raw instanceof String s) || s.isBlank()) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED, "문자열 값이 필요합니다.", List.of("value"));
                }
                String trimmed = s.trim();
                yield new ParsedValue(trimmed, trimmed);
            }
        };
    }

    /** 원화 금액을 엄격히 파싱한다(Double 미사용, numeric(18,2) 자릿수 검증). */
    private static BigDecimal tryParseWonAmount(Object raw, boolean allowSubWon) {
        BigDecimal val = toExactDecimal(raw, true);
        if (val == null || val.signum() <= 0) {
            return null;
        }
        BigDecimal norm = val.stripTrailingZeros();
        int maxScale = allowSubWon ? 2 : 0;
        if (norm.scale() > maxScale || (long) norm.precision() - norm.scale() > 16) {
            return null;
        }
        return val;
    }

    /** 양수 수량을 엄격히 파싱한다(Double 미사용, numeric(18,3) 자릿수 검증). */
    private static BigDecimal tryParsePositiveQty(Object raw) {
        BigDecimal val = toExactDecimal(raw, false);
        if (val == null || val.signum() <= 0) {
            return null;
        }
        BigDecimal norm = val.stripTrailingZeros();
        if (norm.scale() > 3 || (long) norm.precision() - norm.scale() > 15) {
            return null;
        }
        return val;
    }

    /** 납기 일수(1~3650)를 엄격히 파싱한다(Double 미사용). */
    private static Integer tryParseLeadTimeDays(Object raw) {
        BigDecimal val;
        if (raw instanceof String s) {
            String t = s.trim();
            if (!t.matches("\\d{1,9}(\\.0+)?")) {
                return null;
            }
            val = new BigDecimal(t);
        } else {
            val = toExactDecimal(raw, false);
        }
        if (val == null) {
            return null;
        }
        try {
            int i = val.intValueExact();
            return (i >= MIN_LEAD_TIME_DAYS && i <= MAX_LEAD_TIME_DAYS) ? i : null;
        } catch (ArithmeticException e) {
            return null;
        }
    }

    /** Double·Float를 거치지 않고 정확한 BigDecimal만 만든다. */
    private static BigDecimal toExactDecimal(Object raw, boolean allowWonCurrency) {
        if (raw instanceof BigDecimal bd) {
            return bd;
        }
        if (raw instanceof BigInteger bi) {
            return new BigDecimal(bi);
        }
        if (raw instanceof Integer
                || raw instanceof Long
                || raw instanceof Short
                || raw instanceof Byte) {
            return BigDecimal.valueOf(((Number) raw).longValue());
        }
        if (raw instanceof String s) {
            if (s.indexOf('\0') >= 0) {
                return null;
            }
            String t = s.trim();
            if (t.isEmpty()) {
                return null;
            }
            String num;
            if (allowWonCurrency) {
                Matcher m = STRICT_WON_AMOUNT.matcher(t);
                if (!m.matches()) {
                    return null;
                }
                num = m.group("numA") != null ? m.group("numA") : m.group("numB");
            } else {
                if (!STRICT_DECIMAL_TEXT.matcher(t).matches()) {
                    return null;
                }
                num = t;
            }
            try {
                return new BigDecimal(num.replace(",", ""));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static LocalDate tryParseDateInRange(String raw) {
        if (raw == null || raw.indexOf('\0') >= 0) {
            return null;
        }
        try {
            LocalDate d = LocalDate.parse(raw.trim());
            return (!d.isBefore(MIN_DATE) && !d.isAfter(MAX_DATE)) ? d : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void rejectNul(String value, String... field) {
        if (value != null && value.indexOf('\0') >= 0) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "허용되지 않는 문자가 포함되어 있습니다.", List.of(field));
        }
    }

    private static void rejectNulInExtracted(Extracted extracted) {
        if (extracted == null) {
            return;
        }
        rejectNulInFields(extracted.mail());
        rejectNulInFields(extracted.pdf());
    }

    private static void rejectNulInFields(Fields f) {
        if (f == null) {
            return;
        }
        rejectNul(f.itemMatchReason());
        for (Field field :
                List.of(
                        nullSafeField(f.vendorQuoteNo()), nullSafeField(f.rawItemText()),
                        nullSafeField(f.quotedQty()), nullSafeField(f.uom()),
                        nullSafeField(f.finalAmount()), nullSafeField(f.unitPrice()),
                        nullSafeField(f.deliveryDate()), nullSafeField(f.leadTimeDays()),
                        nullSafeField(f.leadTimeBasis()), nullSafeField(f.deliveryRaw()),
                        nullSafeField(f.moq()), nullSafeField(f.priceTerms()),
                        nullSafeField(f.paymentTerms()), nullSafeField(f.validUntil()))) {
            rejectNul(field.value());
            rejectNul(field.snippet());
            rejectNul(field.location());
        }
    }

    private static Field nullSafeField(Field f) {
        return f == null ? new Field(null, null, null) : f;
    }

    /** 기한 뒤에 왔고 아직 반영하기로 하지 않은 견적. */
    private static boolean isLateBlocked(String lateDecision) {
        return "PENDING".equals(lateDecision) || "DECLINED".equals(lateDecision);
    }

    private static boolean isVendorIneligibleForEdit(String vendorStatus) {
        return "REMOVED".equals(vendorStatus) || "ENDED".equals(vendorStatus);
    }

    private static boolean sameDecimal(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        return a != null && b != null && a.compareTo(b) == 0;
    }

    /**
     * 읽지 못한 견적. 첨부를 변환하지 못하면 읽는 중에 머물러 있으므로 1시간이 지난 것도 읽지 못한 것으로 본다. 담당자가 PDF를 고르기를 기다리는 것은 빼고, 고른
     * 뒤에는 고른 때부터 센다.
     */
    private static String unreadable(String quote) {
        return """
        (%1$s.status = 'EXTRACT_FAILED' OR %1$s.status = 'REVIEWING' AND NOT (%1$s.raw_doc_id IS NULL AND %1$s.convert_status = 'PENDING')
         AND COALESCE((SELECT max(s.created_at) FROM venfit.work_record s WHERE s.tenant_id = %1$s.tenant_id AND s.target_type = 'QUOTE'
                       AND s.target_id = %1$s.quote_id AND s.detail ->> 'action' = 'SOURCE_SELECTED'), %1$s.created_at) < now() - interval '1 hour')\
        """
                .formatted(quote);
    }

    private boolean isVendorVersionAmbiguous(UUID rfqVendorId) {
        Integer count =
                jdbc.sql(
                                """
                                SELECT CASE WHEN EXISTS (
                                    SELECT 1 FROM venfit.quote q
                                    WHERE q.rfq_vendor_id = ? AND q.status = 'VERSION_CONFIRM_WAIT'
                                      AND (q.late_decision IS NULL OR q.late_decision = 'ACCEPTED')
                                ) OR EXISTS (
                                    SELECT 1 FROM venfit.quote base
                                    JOIN venfit.mail_message bm ON bm.mail_message_id = base.mail_message_id
                                    JOIN venfit.quote newer ON newer.rfq_vendor_id = base.rfq_vendor_id AND newer.quote_id <> base.quote_id
                                    JOIN venfit.mail_message nm ON nm.mail_message_id = newer.mail_message_id
                                    WHERE base.rfq_vendor_id = ? AND base.status = 'VALID'
                                      AND (base.late_decision IS NULL OR base.late_decision = 'ACCEPTED')
                                      AND (newer.status = 'INCOMPLETE' OR\
                                """
                                        + unreadable("newer")
                                        + """
                                        )
                                              AND (newer.late_decision IS NULL OR newer.late_decision = 'ACCEPTED')
                                              AND (nm.received_at >= bm.received_at OR nm.received_at IS NULL OR bm.received_at IS NULL)
                                        ) THEN 1 ELSE 0 END\
                                        """)
                        .params(rfqVendorId, rfqVendorId)
                        .query(Integer.class)
                        .single();
        return count != null && count == 1;
    }

    private boolean hasLatestQuoteConfirmRecord(UUID tenantId, UUID quoteId) {
        Integer count =
                jdbc.sql(
                                """
                                SELECT count(*) FROM venfit.work_record
                                WHERE tenant_id = ? AND kind = 'STATUS_CHANGED' AND target_type = 'QUOTE' AND target_id = ?
                                  AND detail->>'action' = 'LATEST_QUOTE_CONFIRMED'\
                                """)
                        .params(tenantId, quoteId)
                        .query(Integer.class)
                        .single();
        return count != null && count > 0;
    }

    private QuoteTarget loadQuoteTarget(UUID quoteId, UUID rfqVendorId, UUID tenantId) {
        return jdbc.sql(
                        """
                        SELECT q.quote_id, q.rfq_vendor_id, q.version_no, q.prev_quote_id, q.relation,
                               q.convert_status, q.status, q.is_latest,
                               (rv.first_valid_quote_id = q.quote_id) AS is_first_valid,
                               q.vendor_quote_no, q.raw_item_text, q.item_match::text AS item_match,
                               q.quoted_qty, q.uom, q.final_amount, q.unit_price,
                               q.delivery_date, q.lead_time_days, q.lead_time_basis, q.delivery_raw,
                               q.moq, q.price_terms, q.payment_terms, q.valid_until,
                               q.field_status::text AS field_status,
                               q.source_locations::text AS source_locations,
                               q.missing_fields,
                               q.late_decision, m.received_at
                        FROM venfit.quote q
                        JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = q.rfq_vendor_id
                        JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                        WHERE q.quote_id = ? AND q.rfq_vendor_id = ? AND q.tenant_id = ?\
                        """)
                .params(quoteId, rfqVendorId, tenantId)
                .query((rs, i) ->
                        new QuoteTarget(
                                mapQuoteRow(rs, i),
                                rs.getString("late_decision"),
                                rs.getObject("received_at", OffsetDateTime.class)))
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "견적을 찾을 수 없습니다."));
    }

    private ExtractResponse saveVerified(
            UUID quoteId,
            UUID tenantId,
            QuoteContext ctx,
            Source source,
            boolean suppliedRawDocId,
            String mailBody,
            String markdown,
            Extracted extracted) {
        // U-127·U-128·Handoffs와 같은 순서로 품목행을 먼저 잠근 뒤 업체를 잠근다.
        boolean closed =
                jdbc.sql(
                                "SELECT closed_at IS NOT NULL FROM venfit.purchase_request_line WHERE purchase_request_line_id = ? AND tenant_id = ? FOR UPDATE")
                        .params(ctx.lineId(), tenantId)
                        .query(Boolean.class)
                        .single();
        jdbc.sql(
                        "SELECT 1 FROM venfit.rfq_vendor WHERE rfq_vendor_id = ? AND tenant_id = ? FOR UPDATE")
                .params(ctx.rfqVendorId(), tenantId)
                .query(Integer.class)
                .single();

        QuoteRow current = loadQuoteRow(quoteId, tenantId);
        if (!Objects.equals(source.rawDocId(), loadSource(quoteId, tenantId).rawDocId())) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "읽는 동안 담당자가 견적서 PDF를 바꿨습니다. 바뀐 PDF로 다시 추출해 주세요.",
                    suppliedRawDocId ? List.of("rawDocId") : List.of());
        }
        if (isExtracted(current.status())) {
            rejectReplaced(quoteId);
            return toExtractResponse(current);
        }
        if (closed) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "견적을 읽는 동안 종료된 품목행입니다.");
        }

        Fields mail = extracted == null ? null : extracted.mail();
        Fields pdf = extracted == null ? null : extracted.pdf();

        Map<String, Object> fieldStatus = new LinkedHashMap<>();
        Map<String, Object> sourceLocations = new LinkedHashMap<>();
        List<Mismatch> mismatches = new ArrayList<>();

        String vendorQuoteNo =
                verifyText(
                        "vendorQuoteNo",
                        mail == null ? null : mail.vendorQuoteNo(),
                        mailBody,
                        pdf == null ? null : pdf.vendorQuoteNo(),
                        markdown,
                        false,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        String rawItemText =
                verifyText(
                        "rawItemText",
                        mail == null ? null : mail.rawItemText(),
                        mailBody,
                        pdf == null ? null : pdf.rawItemText(),
                        markdown,
                        false,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        BigDecimal quotedQty =
                verifyDecimal(
                        "quotedQty",
                        mail == null ? null : mail.quotedQty(),
                        mailBody,
                        pdf == null ? null : pdf.quotedQty(),
                        markdown,
                        true,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        String uom =
                verifyText(
                        "uom",
                        mail == null ? null : mail.uom(),
                        mailBody,
                        pdf == null ? null : pdf.uom(),
                        markdown,
                        true,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        BigDecimal finalAmount =
                verifyDecimal(
                        "finalAmount",
                        mail == null ? null : mail.finalAmount(),
                        mailBody,
                        pdf == null ? null : pdf.finalAmount(),
                        markdown,
                        false,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        BigDecimal unitPrice =
                verifyDecimal(
                        "unitPrice",
                        mail == null ? null : mail.unitPrice(),
                        mailBody,
                        pdf == null ? null : pdf.unitPrice(),
                        markdown,
                        false,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        LocalDate deliveryDate =
                verifyDate(
                        "deliveryDate",
                        mail == null ? null : mail.deliveryDate(),
                        mailBody,
                        pdf == null ? null : pdf.deliveryDate(),
                        markdown,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        Integer leadTimeDays =
                verifyInt(
                        "leadTimeDays",
                        mail == null ? null : mail.leadTimeDays(),
                        mailBody,
                        pdf == null ? null : pdf.leadTimeDays(),
                        markdown,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        String deliveryRaw =
                verifyText(
                        "deliveryRaw",
                        mail == null ? null : mail.deliveryRaw(),
                        mailBody,
                        pdf == null ? null : pdf.deliveryRaw(),
                        markdown,
                        false,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        BigDecimal moq =
                verifyDecimal(
                        "moq",
                        mail == null ? null : mail.moq(),
                        mailBody,
                        pdf == null ? null : pdf.moq(),
                        markdown,
                        true,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        String priceTerms =
                verifyText(
                        "priceTerms",
                        mail == null ? null : mail.priceTerms(),
                        mailBody,
                        pdf == null ? null : pdf.priceTerms(),
                        markdown,
                        false,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        String paymentTerms =
                verifyText(
                        "paymentTerms",
                        mail == null ? null : mail.paymentTerms(),
                        mailBody,
                        pdf == null ? null : pdf.paymentTerms(),
                        markdown,
                        false,
                        fieldStatus,
                        sourceLocations,
                        mismatches);
        LocalDate validUntil =
                verifyDate(
                        "validUntil",
                        mail == null ? null : mail.validUntil(),
                        mailBody,
                        pdf == null ? null : pdf.validUntil(),
                        markdown,
                        fieldStatus,
                        sourceLocations,
                        mismatches);

        // 본문은 날짜, PDF는 일수처럼 서로 견줄 수 없으면 어느 쪽 납기인지 확정하지 못한다.
        boolean mailDate = mail != null && hasCandidate(mail.deliveryDate());
        boolean mailDays = mail != null && hasCandidate(mail.leadTimeDays());
        boolean pdfDate = pdf != null && hasCandidate(pdf.deliveryDate());
        boolean pdfDays = pdf != null && hasCandidate(pdf.leadTimeDays());
        if ((mailDate || mailDays)
                && (pdfDate || pdfDays)
                && !(mailDate && pdfDate)
                && !(mailDays && pdfDays)) {
            Field m = mailDate ? mail.deliveryDate() : mail.leadTimeDays();
            Field p = pdfDate ? pdf.deliveryDate() : pdf.leadTimeDays();
            deliveryDate = null;
            leadTimeDays = null;
            fieldStatus.put("leadTimeDays", Map.of("status", "UNVERIFIED"));
            recordMismatch(
                    "deliveryDate", m.value(), loc(m), p.value(), loc(p), fieldStatus, mismatches);
        }

        String leadTimeBasis =
                verifyLeadTimeBasis(
                        leadTimeDays,
                        mail,
                        mailBody,
                        pdf,
                        markdown,
                        fieldStatus,
                        sourceLocations,
                        mismatches);

        // PDF 견적서가 있으면 최종 금액은 PDF에서도 확인해야 한다.
        if (markdown != null
                && finalAmount != null
                && (pdf == null || !hasCandidate(pdf.finalAmount()))) {
            finalAmount = null;
            fieldStatus.put("finalAmount", Map.of("status", "UNVERIFIED", "reason", "NOT_IN_PDF"));
        }

        // 요청 수량·단위와 견적 수량·단위가 다르면 최종 금액은 미확인이다. 단가에 수량을 곱해 역산하지 않는다.
        boolean qtyUomMatch = isQtyUomMatch(quotedQty, uom, ctx.basisQty(), ctx.basisUom());
        if (!qtyUomMatch && finalAmount != null) {
            finalAmount = null;
            if (!isMismatch(fieldStatus, "finalAmount")) {
                fieldStatus.put(
                        "finalAmount",
                        Map.of("status", "UNVERIFIED", "reason", "QTY_OR_UOM_MISMATCH"));
            }
        }

        if (finalAmount != null
                && unitPrice != null
                && quotedQty.compareTo(BigDecimal.ONE) > 0
                && finalAmount.compareTo(unitPrice) == 0) {
            finalAmount = null;
            fieldStatus.put(
                    "finalAmount", Map.of("status", "UNVERIFIED", "reason", "SAME_AS_UNIT_PRICE"));
        }

        boolean itemMatched =
                evaluateItemMatch(
                        rawItemText, ctx.itemName(), ctx.erpItemCode(), ctx.specs(), mail, pdf);
        Map<String, Object> itemMatchMap = new LinkedHashMap<>();
        itemMatchMap.put("matched", itemMatched);
        itemMatchMap.put(
                "status",
                rawItemText == null ? "UNVERIFIED" : (itemMatched ? "MATCHED" : "UNMATCHED"));
        if (ctx.itemName() != null) {
            itemMatchMap.put("requestedItem", ctx.itemName());
        }
        if (rawItemText != null) {
            itemMatchMap.put("rawItemText", rawItemText);
        }
        if (mail != null && Boolean.FALSE.equals(mail.itemMatched())
                || pdf != null && Boolean.FALSE.equals(pdf.itemMatched())) {
            itemMatchMap.put("extractorMatched", false);
        }
        String matchReason =
                firstNonNull(
                        mail == null ? null : mail.itemMatchReason(),
                        pdf == null ? null : pdf.itemMatchReason());
        if (rawItemText != null && !itemMatched && !ItemMatch.specified(rawItemText, ctx.specs())) {
            matchReason = "요청 규격이 견적에 없거나 다릅니다.";
        }
        if (matchReason != null) {
            itemMatchMap.put("reason", matchReason);
        }

        ValidityResult eval =
                evaluateValidity(
                        itemMatched,
                        quotedQty,
                        uom,
                        ctx.basisQty(),
                        ctx.basisUom(),
                        finalAmount,
                        deliveryDate,
                        leadTimeDays,
                        leadTimeBasis,
                        fieldStatus);
        List<String> missingFields = eval.missingFields();
        boolean valid = eval.valid();

        // 지연 여부는 견적을 만들 때 정했다. 그 뒤의 기한 연장이나 담당자의 결정(U-064)을 덮지 않는다.
        boolean lateBlocked =
                isLateBlocked(loadQuoteTarget(quoteId, ctx.rfqVendorId(), tenantId).lateDecision());
        LatestDecision decision =
                decideLatestStatus(
                        quoteId, ctx.rfqVendorId(), ctx.receivedAt(), lateBlocked, valid, false);
        String newStatus = decision.status();
        boolean newIsLatest = decision.isLatest();

        jdbc.sql(
                        """
                        UPDATE venfit.quote
                        SET vendor_quote_no = ?, raw_item_text = ?, item_match = ?::jsonb,
                            quoted_qty = ?, uom = ?, final_amount = ?, unit_price = ?,
                            delivery_date = ?, lead_time_days = ?, lead_time_basis = ?, delivery_raw = ?,
                            moq = ?, price_terms = ?, payment_terms = ?, valid_until = ?,
                            source_locations = ?::jsonb, field_status = ?::jsonb, missing_fields = ?, convert_status = 'CONVERTED',
                            md_raw_doc_id = COALESCE(?::uuid, md_raw_doc_id), status = ?, is_latest = ?, updated_at = clock_timestamp()
                        WHERE quote_id = ? AND tenant_id = ?\
                        """)
                .params(
                        vendorQuoteNo,
                        rawItemText,
                        support.toJson(itemMatchMap),
                        quotedQty,
                        uom,
                        finalAmount,
                        unitPrice,
                        deliveryDate,
                        leadTimeDays,
                        leadTimeBasis,
                        deliveryRaw,
                        moq,
                        priceTerms,
                        paymentTerms,
                        validUntil,
                        support.toJson(sourceLocations),
                        support.toJson(fieldStatus),
                        missingFields.isEmpty() ? null : missingFields.toArray(String[]::new),
                        // 읽는 동안 담당자가 같은 PDF를 다시 고르면 변환본 연결이 지워진다
                        source.mdRawDocId(),
                        newStatus,
                        newIsLatest,
                        quoteId,
                        tenantId)
                .update();
        support.notifyValidation(quoteId, tenantId);

        if (decision.updateVendorAsLatest()) {
            updateVendorForLatestValid(ctx.rfqVendorId(), quoteId, ctx.receivedAt());
        } else if (decision.markVendorReview()) {
            markVendorReview(ctx.rfqVendorId());
        }

        if (decision.updateVendorAsLatest()
                || (!valid
                        && decision.markVendorReview()
                        && hasOpenComparison(ctx.lineId(), tenantId)
                        && quoteId.equals(
                                comparisons
                                        .activeQuoteByVendor(ctx.lineId())
                                        .get(ctx.rfqVendorId())))) {
            tasks.enqueue(
                    new Tasks.TaskCommand(
                            "MAIL_RECEIVED",
                            quoteId.toString(),
                            "QUOTE_COMPARE",
                            ctx.lineId(),
                            "SYSTEM",
                            Map.of("quoteId", quoteId.toString())));
        }

        Map<String, Object> workDetail = new LinkedHashMap<>();
        workDetail.put("version_no", current.versionNo());
        workDetail.put("valid", valid);
        workDetail.put("status", newStatus);
        workDetail.put("has_final_amount", finalAmount != null);
        if (quotedQty != null) {
            workDetail.put("quoted_qty", QuoteSupport.qty(quotedQty));
        }
        if (uom != null) {
            workDetail.put("uom", uom);
        }
        if (deliveryDate != null) {
            workDetail.put("delivery_date", deliveryDate.toString());
        }
        if (leadTimeDays != null) {
            workDetail.put("lead_time_days", leadTimeDays);
        }
        if (leadTimeBasis != null) {
            workDetail.put("lead_time_basis", leadTimeBasis);
        }
        if (!missingFields.isEmpty()) {
            workDetail.put("missing_fields", missingFields);
        }
        support.appendWork(
                ctx.purchaseRequestId(),
                ctx.lineId(),
                "QUOTE_EXTRACTED",
                "TOOL",
                "quote.extract",
                "QUOTE",
                quoteId,
                current.status(),
                newStatus,
                workDetail);

        return new ExtractResponse(
                vendorQuoteNo,
                rawItemText,
                itemMatchMap,
                QuoteSupport.qty(quotedQty),
                uom,
                QuoteSupport.money(finalAmount),
                QuoteSupport.money(unitPrice),
                deliveryDate,
                leadTimeDays,
                leadTimeBasis,
                deliveryRaw,
                QuoteSupport.qty(moq),
                priceTerms,
                paymentTerms,
                validUntil,
                fieldStatus,
                sourceLocations,
                mismatches);
    }

    /** T-16, U-127, U-128이 함께 쓰는 유효 판정(품목 일치, 수량·단위 일치, 최종 금액, 납기와 기준). */
    static ValidityResult evaluateValidity(
            boolean itemMatched,
            BigDecimal quotedQty,
            String uom,
            BigDecimal basisQty,
            String basisUom,
            BigDecimal finalAmount,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String leadTimeBasis,
            Map<String, Object> fieldStatus) {
        boolean qtyUomMatch = isQtyUomMatch(quotedQty, uom, basisQty, basisUom);
        List<String> missingFields = new ArrayList<>();
        if (!itemMatched) {
            missingFields.add("itemMatch");
        }
        if (quotedQty == null) {
            missingFields.add("quotedQty");
        }
        if (uom == null) {
            missingFields.add("uom");
        }
        if (finalAmount == null) {
            missingFields.add("finalAmount");
        }
        boolean hasDelivery = deliveryDate != null || leadTimeDays != null;
        boolean leadBasisValid =
                "CALENDAR_DAYS".equals(leadTimeBasis) || "BUSINESS_DAYS".equals(leadTimeBasis);
        boolean dateBuyerConfirmed =
                deliveryDate != null && isBuyerConfirmed(fieldStatus, "deliveryDate");
        boolean leadBuyerConfirmed =
                leadTimeDays != null
                        && (isBuyerConfirmed(fieldStatus, "leadTimeDays")
                                || isBuyerConfirmed(fieldStatus, "leadTimeBasis"))
                        && !isMismatch(fieldStatus, "leadTimeDays");
        boolean leadBasisUnknown;
        boolean deliverySettled;
        if (dateBuyerConfirmed && leadBuyerConfirmed) {
            leadBasisUnknown = !leadBasisValid;
            deliverySettled = true;
        } else if (dateBuyerConfirmed) {
            leadBasisUnknown = false;
            deliverySettled = true;
        } else if (leadBuyerConfirmed) {
            leadBasisUnknown = !leadBasisValid;
            deliverySettled = true;
        } else {
            leadBasisUnknown = deliveryDate == null && leadTimeDays != null && !leadBasisValid;
            deliverySettled =
                    Stream.of("deliveryDate", "leadTimeDays")
                            .allMatch(f ->
                                    !(fieldStatus.get(f) instanceof Map<?, ?> s)
                                            || isConfirmedFieldStatus(s.get("status")));
        }
        if (!hasDelivery) {
            missingFields.add("delivery");
        } else if (leadBasisUnknown) {
            missingFields.add("leadTimeBasis");
        }
        if (hasDelivery && !deliverySettled) {
            missingFields.add("delivery");
        }
        boolean valid =
                itemMatched
                        && qtyUomMatch
                        && finalAmount != null
                        && hasDelivery
                        && deliverySettled
                        && !leadBasisUnknown;
        return new ValidityResult(valid, missingFields);
    }

    /** 비교표를 만든 적이 있고 아직 업체를 선정하지 않았는지. 보류 중에 등록한 작업은 재개한 뒤 시작한다. */
    private boolean hasOpenComparison(UUID lineId, UUID tenantId) {
        return jdbc.sql(
                        """
                        SELECT count(*) FILTER (WHERE kind = 'COMPARISON') > 0
                           AND count(*) FILTER (WHERE status = 'CONFIRMED') = 0
                        FROM venfit.quote_comparison
                        WHERE purchase_request_line_id = ? AND tenant_id = ?\
                        """)
                .params(lineId, tenantId)
                .query(Boolean.class)
                .single();
    }

    /** T-16과 U-127이 함께 쓰는 최신 여부·견적 상태 결정. */
    private LatestDecision decideLatestStatus(
            UUID quoteId,
            UUID rfqVendorId,
            OffsetDateTime receivedAt,
            boolean latePendingOrDeclined,
            boolean valid,
            boolean keepCurrentLatest) {
        if (latePendingOrDeclined) {
            return new LatestDecision(valid ? "VALID" : "INCOMPLETE", false, false, false);
        }
        if (keepCurrentLatest) {
            return valid
                    ? new LatestDecision("VALID", true, true, false)
                    : new LatestDecision("INCOMPLETE", true, false, true);
        }
        LatestQuote existingLatest =
                jdbc.sql(
                                """
                                SELECT q.quote_id, m.received_at
                                FROM venfit.quote q
                                JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                                WHERE q.rfq_vendor_id = ? AND q.is_latest = true AND q.quote_id <> ?
                                LIMIT 1\
                                """)
                        .params(rfqVendorId, quoteId)
                        .query((rs, i) ->
                                new LatestQuote(
                                        rs.getObject("quote_id", UUID.class),
                                        rs.getObject("received_at", OffsetDateTime.class)))
                        .optional()
                        .orElse(null);

        // 먼저 받은 회신을 늦게 읽은 것이면 최신 견적과 업체 상태를 건드리지 않는다.
        boolean older = existingLatest != null && isBefore(receivedAt, existingLatest.receivedAt());
        if (valid
                && (existingLatest == null || isBefore(existingLatest.receivedAt(), receivedAt))) {
            if (existingLatest != null) {
                jdbc.sql(
                                """
                                UPDATE venfit.quote
                                SET is_latest = false,
                                    status = CASE WHEN status = 'VALID' THEN 'SUPERSEDED' ELSE status END,
                                    updated_at = clock_timestamp()
                                WHERE quote_id = ?\
                                """)
                        .param(existingLatest.quoteId())
                        .update();
            }
            return new LatestDecision("VALID", true, true, false);
        }
        String status = !valid ? "INCOMPLETE" : older ? "SUPERSEDED" : "VERSION_CONFIRM_WAIT";
        return new LatestDecision(status, false, false, !older);
    }

    /** 유효 견적이 최신이 될 때 업체 상태와 최초·최신 견적 참조를 갱신한다. REMOVED·ENDED·NEGOTIATING 상태는 덮지 않는다. */
    private void updateVendorForLatestValid(
            UUID rfqVendorId, UUID quoteId, OffsetDateTime receivedAt) {
        jdbc.sql(
                        """
                        UPDATE venfit.rfq_vendor
                        SET latest_quote_id = ?,
                            first_valid_quote_id = COALESCE(first_valid_quote_id, ?),
                            status = CASE
                                WHEN status IN ('REMOVED', 'ENDED', 'NEGOTIATING') THEN status
                                WHEN EXISTS (
                                    SELECT 1 FROM venfit.quote n JOIN venfit.mail_message m ON m.mail_message_id = n.mail_message_id
                                    WHERE n.rfq_vendor_id = ? AND n.quote_id <> ?
                                      AND (n.late_decision IS NULL OR n.late_decision = 'ACCEPTED')
                                      AND n.status <> 'SUPERSEDED' AND m.received_at >= ?
                                ) OR EXISTS (
                                    SELECT 1 FROM venfit.mail_message m
                                    JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = ?
                                    WHERE\
                        """
                                + QuoteComparisons.mailLinkedTo("m", "rv.rfq_vendor_id")
                                + """
                                              AND m.direction = 'IN' AND m.process_status = 'LINKED'
                                              AND m.reply_type IS NULL
                                              AND NOT COALESCE(m.received_at > rv.reply_deadline, false)
                                              AND m.received_at >= ?
                                        ) THEN 'QUOTE_REVIEW' ELSE 'QUOTED' END,
                                    updated_at = now()
                                WHERE rfq_vendor_id = ?\
                                """)
                // 더 늦게 받은 견적·미분류 회신이 있으면 비교에서 보류되므로 견적 완료로 표시하지 않는다.
                .params(
                        quoteId,
                        quoteId,
                        rfqVendorId,
                        quoteId,
                        receivedAt,
                        rfqVendorId,
                        receivedAt,
                        rfqVendorId)
                .update();
    }

    private void markVendorReview(UUID rfqVendorId) {
        jdbc.sql(
                        """
                        UPDATE venfit.rfq_vendor
                        SET status = CASE WHEN status IN ('REMOVED', 'ENDED', 'NEGOTIATING') THEN status ELSE 'QUOTE_REVIEW' END,
                            updated_at = now()
                        WHERE rfq_vendor_id = ?\
                        """)
                .param(rfqVendorId)
                .update();
    }

    /** 다른 쪽 납기를 담당자가 확인해 비운 값은 확인 상태에 남긴다. */
    private static void putCleared(Map<String, Object> fieldStatus, String name, Object value) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("status", "UNVERIFIED");
        entry.put("reason", "OTHER_CONFIRMED");
        entry.put("value", value.toString());
        entry.put("previous", fieldStatus.get(name));
        fieldStatus.put(name, entry);
    }

    static boolean isQtyUomMatch(
            BigDecimal quotedQty, String uom, BigDecimal basisQty, String basisUom) {
        return quotedQty != null
                && uom != null
                && basisQty != null
                && basisUom != null
                && quotedQty.compareTo(basisQty) == 0
                && unit(uom).equals(unit(basisUom));
    }

    private static String unit(String uom) {
        String unit = uom.trim().toLowerCase(Locale.ROOT);
        return "개".equals(unit) ? "ea" : unit;
    }

    private static boolean isItemMatched(Object itemMatch, Map<String, Object> fieldStatus) {
        if (isMismatch(fieldStatus, "itemMatch")) {
            return false;
        }
        return itemMatch instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("matched"));
    }

    private static boolean isConfirmedFieldStatus(Object status) {
        return "VERIFIED".equals(status) || "BUYER_CONFIRMED".equals(status);
    }

    private static boolean isBuyerConfirmed(Map<String, Object> fieldStatus, String name) {
        return fieldStatus.get(name) instanceof Map<?, ?> m
                && "BUYER_CONFIRMED".equals(m.get("status"));
    }

    /** 받은 시각이 업체의 회신 기한을 넘겼는지 판단한다. 기한이 없으면 지나지 않은 것이다. */
    private static boolean isAfterDeadline(
            OffsetDateTime receivedAt, OffsetDateTime replyDeadline) {
        return receivedAt != null && replyDeadline != null && receivedAt.isAfter(replyDeadline);
    }

    /** 받은 시각이 비어 있으면 순서를 모르는 것이다. */
    private static boolean isBefore(OffsetDateTime a, OffsetDateTime b) {
        return a != null && b != null && a.isBefore(b);
    }

    private static String lf(String text) {
        return text == null ? null : text.replace("\r\n", "\n");
    }

    private static boolean isExtracted(String status) {
        return !"REVIEWING".equals(status) && !"EXTRACT_FAILED".equals(status);
    }

    private static boolean isMismatch(Map<String, Object> fieldStatus, String name) {
        return fieldStatus.get(name) instanceof Map<?, ?> m && "MISMATCH".equals(m.get("status"));
    }

    private String verifyText(
            String name,
            Field mailField,
            String mailBody,
            Field pdfField,
            String markdown,
            boolean ignoreCase,
            Map<String, Object> fieldStatus,
            Map<String, Object> sourceLocations,
            List<Mismatch> mismatches) {
        String mVal = verifiedText(mailField, mailBody, ignoreCase);
        String pVal = verifiedText(pdfField, markdown, ignoreCase);
        if (mVal != null && pVal != null) {
            boolean same =
                    ignoreCase
                            ? unit(mVal).equals(unit(pVal))
                            : "priceTerms".equals(name)
                                    ? priceTerms(mVal).equals(priceTerms(pVal))
                                    : normalizeWs(mVal).equals(normalizeWs(pVal));
            if (!same) {
                recordMismatch(
                        name, mVal, loc(mailField), pVal, loc(pdfField), fieldStatus, mismatches);
                return null;
            }
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, loc(mailField), loc(pdfField));
            return mVal;
        }
        if (mVal != null && !hasCandidate(pdfField)) {
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, loc(mailField), null);
            return mVal;
        }
        if (pVal != null && !hasCandidate(mailField)) {
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, null, loc(pdfField));
            return pVal;
        }
        if (hasCandidate(mailField) || hasCandidate(pdfField)) {
            fieldStatus.put(name, Map.of("status", "UNVERIFIED"));
        }
        return null;
    }

    private BigDecimal verifyDecimal(
            String name,
            Field mailField,
            String mailBody,
            Field pdfField,
            String markdown,
            boolean isQty,
            Map<String, Object> fieldStatus,
            Map<String, Object> sourceLocations,
            List<Mismatch> mismatches) {
        BigDecimal mVal = verifiedDecimal(name, isQty, mailField, mailBody);
        BigDecimal pVal = verifiedDecimal(name, isQty, pdfField, markdown);
        if (!isQty) {
            mVal = isWon(name, mVal, mailField, mailBody) ? mVal : null;
            pVal = isWon(name, pVal, pdfField, markdown) ? pVal : null;
        }
        if (mVal != null && pVal != null) {
            if (mVal.compareTo(pVal) != 0) {
                String mf = isQty ? QuoteSupport.qty(mVal) : QuoteSupport.money(mVal);
                String pf = isQty ? QuoteSupport.qty(pVal) : QuoteSupport.money(pVal);
                recordMismatch(
                        name, mf, loc(mailField), pf, loc(pdfField), fieldStatus, mismatches);
                return null;
            }
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, loc(mailField), loc(pdfField));
            return mVal;
        }
        if (mVal != null && !hasCandidate(pdfField)) {
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, loc(mailField), null);
            return mVal;
        }
        if (pVal != null && !hasCandidate(mailField)) {
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, null, loc(pdfField));
            return pVal;
        }
        if (hasCandidate(mailField) || hasCandidate(pdfField)) {
            fieldStatus.put(name, Map.of("status", "UNVERIFIED"));
        }
        return null;
    }

    private Integer verifyInt(
            String name,
            Field mailField,
            String mailBody,
            Field pdfField,
            String markdown,
            Map<String, Object> fieldStatus,
            Map<String, Object> sourceLocations,
            List<Mismatch> mismatches) {
        Integer mVal = verifiedInt(mailField, mailBody);
        Integer pVal = verifiedInt(pdfField, markdown);
        if (mVal != null && pVal != null) {
            if (!mVal.equals(pVal)) {
                recordMismatch(
                        name,
                        mVal.toString(),
                        loc(mailField),
                        pVal.toString(),
                        loc(pdfField),
                        fieldStatus,
                        mismatches);
                return null;
            }
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, loc(mailField), loc(pdfField));
            return mVal;
        }
        if (mVal != null && !hasCandidate(pdfField)) {
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, loc(mailField), null);
            return mVal;
        }
        if (pVal != null && !hasCandidate(mailField)) {
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, null, loc(pdfField));
            return pVal;
        }
        if (hasCandidate(mailField) || hasCandidate(pdfField)) {
            fieldStatus.put(name, Map.of("status", "UNVERIFIED"));
        }
        return null;
    }

    private LocalDate verifyDate(
            String name,
            Field mailField,
            String mailBody,
            Field pdfField,
            String markdown,
            Map<String, Object> fieldStatus,
            Map<String, Object> sourceLocations,
            List<Mismatch> mismatches) {
        LocalDate mVal = verifiedDate(mailField, mailBody);
        LocalDate pVal = verifiedDate(pdfField, markdown);
        if (mVal != null && pVal != null) {
            if (!mVal.equals(pVal)) {
                recordMismatch(
                        name,
                        mVal.toString(),
                        loc(mailField),
                        pVal.toString(),
                        loc(pdfField),
                        fieldStatus,
                        mismatches);
                return null;
            }
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, loc(mailField), loc(pdfField));
            return mVal;
        }
        if (mVal != null && !hasCandidate(pdfField)) {
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, loc(mailField), null);
            return mVal;
        }
        if (pVal != null && !hasCandidate(mailField)) {
            fieldStatus.put(name, Map.of("status", "VERIFIED"));
            putLocation(sourceLocations, name, null, loc(pdfField));
            return pVal;
        }
        if (hasCandidate(mailField) || hasCandidate(pdfField)) {
            fieldStatus.put(name, Map.of("status", "UNVERIFIED"));
        }
        return null;
    }

    private String verifyLeadTimeBasis(
            Integer leadTimeDays,
            Fields mail,
            String mailBody,
            Fields pdf,
            String markdown,
            Map<String, Object> fieldStatus,
            Map<String, Object> sourceLocations,
            List<Mismatch> mismatches) {
        if (leadTimeDays == null) {
            return null;
        }
        Field mBasisField =
                mail == null
                        ? null
                        : firstNonNull(
                                mail.leadTimeBasis(), mail.deliveryRaw(), mail.leadTimeDays());
        Field pBasisField =
                pdf == null
                        ? null
                        : firstNonNull(pdf.leadTimeBasis(), pdf.deliveryRaw(), pdf.leadTimeDays());
        String mBasis = detectBasisFromSource(mBasisField, mailBody);
        String pBasis = detectBasisFromSource(pBasisField, markdown);

        if (mBasis != null
                && pBasis != null
                && !"UNKNOWN".equals(mBasis)
                && !"UNKNOWN".equals(pBasis)
                && !mBasis.equals(pBasis)) {
            recordMismatch(
                    "leadTimeBasis",
                    mBasis,
                    loc(mBasisField),
                    pBasis,
                    loc(pBasisField),
                    fieldStatus,
                    mismatches);
            return "UNKNOWN";
        }
        String chosen =
                (!"UNKNOWN".equals(mBasis) && mBasis != null)
                        ? mBasis
                        : (!"UNKNOWN".equals(pBasis) && pBasis != null) ? pBasis : "UNKNOWN";
        if ("UNKNOWN".equals(chosen)) {
            fieldStatus.put("leadTimeBasis", Map.of("status", "UNVERIFIED"));
        } else {
            fieldStatus.put("leadTimeBasis", Map.of("status", "VERIFIED"));
            putLocation(
                    sourceLocations,
                    "leadTimeBasis",
                    "UNKNOWN".equals(mBasis) ? null : loc(mBasisField),
                    "UNKNOWN".equals(pBasis) ? null : loc(pBasisField));
        }
        return chosen;
    }

    private static String detectBasisFromSource(Field field, String sourceText) {
        if (field == null
                || field.snippet() == null
                || !snippetInSource(field.snippet(), sourceText)) {
            return null;
        }
        String s = field.snippet().toLowerCase(Locale.ROOT);
        boolean business =
                s.contains("영업일")
                        || s.contains("워킹데이")
                        || s.contains("근무일")
                        || s.contains("business day");
        boolean calendar = s.contains("달력일") || s.contains("역일") || s.contains("calendar day");
        if (business && !calendar) {
            return "BUSINESS_DAYS";
        }
        if (calendar && !business) {
            return "CALENDAR_DAYS";
        }
        return "UNKNOWN";
    }

    private static String verifiedText(Field field, String sourceText, boolean ignoreCase) {
        if (!hasCandidate(field) || !snippetInSource(field.snippet(), sourceText)) {
            return null;
        }
        String v = field.value().trim();
        String sn = normalizeWs(field.snippet());
        String vn = normalizeWs(v);
        boolean present =
                ignoreCase
                        ? sn.toLowerCase(Locale.ROOT).contains(vn.toLowerCase(Locale.ROOT))
                        : sn.contains(vn);
        return present ? v : null;
    }

    private static BigDecimal verifiedDecimal(
            String name, boolean isQty, Field field, String sourceText) {
        if (!hasCandidate(field) || !snippetInSource(field.snippet(), sourceText)) {
            return null;
        }
        BigDecimal expected =
                isQty
                        ? tryParsePositiveQty(field.value())
                        : tryParseWonAmount(field.value(), !"finalAmount".equals(name));
        if (expected == null) {
            return null;
        }
        Matcher m = NUMBER_TOKEN.matcher(field.snippet());
        while (m.find()) {
            BigDecimal found = parseDecimal(m.group());
            if (found != null && found.compareTo(expected) == 0) {
                return expected;
            }
        }
        return null;
    }

    /** 원문에서 그 금액이 적힌 줄을 보고 원화 금액인지 확인한다. 외화, 천원·만원 단위, 0원, 단가만 적힌 줄은 받지 않는다. */
    private static boolean isWon(String name, BigDecimal value, Field field, String source) {
        if (value == null || value.signum() <= 0 || WON_UNIT.matcher(source).find()) {
            return false;
        }
        boolean isFinal = "finalAmount".equals(name);
        if (isFinal && value.stripTrailingZeros().scale() > 0) {
            return false;
        }
        String snippet = field.snippet().trim();
        boolean unitPrice = false;
        boolean other = false;
        for (int at = source.indexOf(snippet); at >= 0; at = source.indexOf(snippet, at + 1)) {
            int from = source.lastIndexOf('\n', at) + 1;
            int to = source.indexOf('\n', at + snippet.length());
            String line = source.substring(from, to < 0 ? source.length() : to);
            boolean won = WON_MARK.matcher(line).find();
            if (FOREIGN_CURRENCY.matcher(won ? line : source).find()
                    || isFinal && line.contains("단가") && !TOTAL_LABEL.matcher(line).find()) {
                return false;
            }
            Matcher m = NUMBER_TOKEN.matcher(line);
            while (m.find()) {
                BigDecimal found = parseDecimal(m.group());
                if (found == null || found.compareTo(value) != 0) {
                    continue;
                }
                if (SCALED.matcher(line.substring(m.end())).lookingAt()) {
                    return false;
                }
                if (labelledAsUnitPrice(line.substring(0, m.start()))) {
                    unitPrice = true;
                } else {
                    other = true;
                }
            }
        }
        return !isFinal || other || !unitPrice;
    }

    /** 한 줄에 단가와 합계가 같이 있으면 숫자 바로 앞의 이름표를 따른다. */
    private static boolean labelledAsUnitPrice(String before) {
        int unit = before.lastIndexOf("단가");
        return unit >= 0 && !TOTAL_LABEL.matcher(before.substring(unit)).find();
    }

    private static Integer verifiedInt(Field field, String sourceText) {
        if (!hasCandidate(field) || !snippetInSource(field.snippet(), sourceText)) {
            return null;
        }
        Integer expected = tryParseLeadTimeDays(field.value());
        if (expected == null) {
            return null;
        }
        BigDecimal expectedDec = BigDecimal.valueOf(expected);
        Matcher m = NUMBER_TOKEN.matcher(field.snippet());
        while (m.find()) {
            BigDecimal found = parseDecimal(m.group());
            if (found != null && found.compareTo(expectedDec) == 0) {
                return expected;
            }
        }
        return null;
    }

    private static LocalDate verifiedDate(Field field, String sourceText) {
        if (!hasCandidate(field) || !snippetInSource(field.snippet(), sourceText)) {
            return null;
        }
        LocalDate expected = tryParseDateInRange(field.value());
        if (expected == null) {
            return null;
        }
        if (containsDate(field.snippet(), expected)) {
            return expected;
        }
        return null;
    }

    static boolean containsDate(String snippet, LocalDate expected) {
        for (Pattern p : List.of(DATE_SEP, DATE_KR)) {
            Matcher m = p.matcher(snippet);
            while (m.find()) {
                try {
                    LocalDate parsed =
                            LocalDate.of(
                                    Integer.parseInt(m.group(1)),
                                    Integer.parseInt(m.group(2)),
                                    Integer.parseInt(m.group(3)));
                    if (parsed.equals(expected)) {
                        return true;
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
        return false;
    }

    private static boolean snippetInSource(String snippet, String sourceText) {
        if (snippet == null || snippet.isBlank() || sourceText == null || sourceText.isBlank()) {
            return false;
        }
        return sourceText.contains(snippet) || sourceText.contains(snippet.trim());
    }

    private static BigDecimal parseDecimal(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.replace(",", "").replace("원", "").replaceAll("\\s+", "");
        if (cleaned.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean evaluateItemMatch(
            String rawItemText,
            String itemName,
            String erpItemCode,
            Object specs,
            Fields mail,
            Fields pdf) {
        if (rawItemText == null || rawItemText.isBlank()) {
            return false;
        }
        Boolean byMail = mail == null ? null : mail.itemMatched();
        Boolean byPdf = pdf == null ? null : pdf.itemMatched();
        if (Boolean.FALSE.equals(byMail) || Boolean.FALSE.equals(byPdf)) {
            return false;
        }
        return ItemMatch.named(rawItemText, itemName, erpItemCode, byMail != null || byPdf != null)
                && ItemMatch.specified(rawItemText, specs);
    }

    private static void recordMismatch(
            String name,
            String mailVal,
            String mailLoc,
            String pdfVal,
            String pdfLoc,
            Map<String, Object> fieldStatus,
            List<Mismatch> mismatches) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("status", "MISMATCH");
        entry.put("mailValue", mailVal);
        entry.put("mailLocation", mailLoc);
        entry.put("pdfValue", pdfVal);
        entry.put("pdfLocation", pdfLoc);
        fieldStatus.put(name, entry);
        mismatches.add(new Mismatch(name, mailVal, mailLoc, pdfVal, pdfLoc));
    }

    private static void putLocation(
            Map<String, Object> sourceLocations, String name, String mailLoc, String pdfLoc) {
        if (mailLoc != null && pdfLoc != null) {
            sourceLocations.put(name, Map.of("mail", mailLoc, "pdf", pdfLoc));
        } else if (mailLoc != null) {
            sourceLocations.put(name, mailLoc);
        } else if (pdfLoc != null) {
            sourceLocations.put(name, pdfLoc);
        }
    }

    private static boolean hasCandidate(Field f) {
        return f != null && f.value() != null && !f.value().isBlank();
    }

    private static String loc(Field f) {
        return f == null ? null : f.location();
    }

    /** "부가세 별도"와 "VAT별도"는 같은 조건이다. 무엇의 별도인지 없는 말과 소수점일 수 있는 숫자 사이 쉼표는 다르면 불일치로 남긴다. */
    private static String priceTerms(String s) {
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s()\\[\\]:]", "")
                .replaceAll("(?<!\\d),|,(?!\\d)", "")
                .replaceAll("(부가가치세|부가세|vat)+", "vat");
    }

    private static String normalizeWs(String s) {
        return s.trim().replaceAll("\\s+", " ");
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    /** 회신 수집은 PDF로 확인한 첨부만 ALLOWED로 저장한다. */
    private List<Map<?, ?>> allowedPdfs(String attachmentsJson) {
        return attachments(attachmentsJson)
                .filter(a -> "ALLOWED".equals(a.get("scanStatus")))
                .toList();
    }

    /** 막힌 첨부 중 견적서일 수 있는 것. 스캔한 견적서일 수 있어 그림도 막힌 것으로 본다. */
    // shortcut: 메일 프로그램이 붙이는 서명 그림(image001.png)·전자서명·일정·명함만 이름으로 뺀다, 첨부 검사기가 생기면 그 판단을 쓴다
    private List<Map<?, ?>> blockedDocuments(String attachmentsJson) {
        return attachments(attachmentsJson)
                .filter(a ->
                        "BLOCKED".equals(a.get("scanStatus"))
                                && !String.valueOf(a.get("name"))
                                        .toLowerCase(Locale.ROOT)
                                        .matches("image\\d+\\.(png|jpe?g|gif)|.*\\.(p7s|ics|vcf)"))
                .toList();
    }

    private Stream<Map<?, ?>> attachments(String attachmentsJson) {
        return support.parseAny(attachmentsJson) instanceof List<?> list
                ? list.stream().filter(Map.class::isInstance).map(a -> (Map<?, ?>) a)
                : Stream.empty();
    }

    private static UUID rawDocId(Map<?, ?> attachment) {
        String id = firstString(attachment, "rawDocId", "raw_doc_id");
        try {
            return id == null ? null : UUID.fromString(id.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private Source loadSource(UUID quoteId, UUID tenantId) {
        return jdbc.sql(
                        """
                        SELECT q.raw_doc_id, q.md_raw_doc_id, q.mail_message_id, m.attachments::text AS attachments
                        FROM venfit.quote q JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                        WHERE q.quote_id = ? AND q.tenant_id = ?\
                        """)
                .params(quoteId, tenantId)
                .query((rs, i) ->
                        new Source(
                                rs.getObject("mail_message_id", UUID.class),
                                rs.getObject("raw_doc_id", UUID.class),
                                rs.getObject("md_raw_doc_id", UUID.class),
                                attachments(rs.getString("attachments")).toList(),
                                allowedPdfs(rs.getString("attachments")),
                                blockedDocuments(rs.getString("attachments"))))
                .single();
    }

    private static boolean isMailOnly(Source source) {
        return source.rawDocId() == null && source.pdfs().isEmpty() && source.blocked().isEmpty();
    }

    private static String firstString(Map<?, ?> map, String... keys) {
        for (String k : keys) {
            Object v = map.get(k);
            if (v != null) {
                return v.toString();
            }
        }
        return null;
    }

    private QuoteContext loadContext(UUID quoteId, UUID tenantId) {
        return jdbc.sql(
                        """
                        SELECT q.quote_id, q.rfq_vendor_id, q.mail_message_id, q.status, q.convert_status,
                               l.purchase_request_id, r.purchase_request_line_id,
                               m.received_at,
                               l.item_name, l.erp_item_code, l.specs::text AS specs,
                               COALESCE(l.erp_qty, l.requested_qty) AS basis_qty,
                               COALESCE(l.erp_uom, l.requested_uom) AS basis_uom
                        FROM venfit.quote q
                        JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = q.rfq_vendor_id
                        JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                        JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                        WHERE q.quote_id = ? AND q.tenant_id = ?\
                        """)
                .params(quoteId, tenantId)
                .query((rs, i) ->
                        new QuoteContext(
                                rs.getObject("quote_id", UUID.class),
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getObject("mail_message_id", UUID.class),
                                rs.getString("status"),
                                rs.getString("convert_status"),
                                rs.getObject("purchase_request_id", UUID.class),
                                rs.getObject("purchase_request_line_id", UUID.class),
                                rs.getObject("received_at", OffsetDateTime.class),
                                rs.getString("item_name"),
                                rs.getString("erp_item_code"),
                                support.parseAny(rs.getString("specs")),
                                rs.getBigDecimal("basis_qty"),
                                rs.getString("basis_uom")))
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "견적을 찾을 수 없습니다."));
    }

    private QuoteRow loadQuoteRow(UUID quoteId, UUID tenantId) {
        return jdbc.sql(
                        """
                        SELECT q.quote_id, q.rfq_vendor_id, q.version_no, q.prev_quote_id, q.relation,
                               q.convert_status, q.status, q.is_latest,
                               (rv.first_valid_quote_id = q.quote_id) AS is_first_valid,
                               q.vendor_quote_no, q.raw_item_text, q.item_match::text AS item_match,
                               q.quoted_qty, q.uom, q.final_amount, q.unit_price,
                               q.delivery_date, q.lead_time_days, q.lead_time_basis, q.delivery_raw,
                               q.moq, q.price_terms, q.payment_terms, q.valid_until,
                               q.field_status::text AS field_status,
                               q.source_locations::text AS source_locations,
                               q.missing_fields
                        FROM venfit.quote q
                        JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = q.rfq_vendor_id
                        WHERE q.quote_id = ? AND q.tenant_id = ?\
                        """)
                .params(quoteId, tenantId)
                .query(this::mapQuoteRow)
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "견적을 찾을 수 없습니다."));
    }

    QuoteRow mapQuoteRow(ResultSet rs, int rowNum) throws SQLException {
        return new QuoteRow(
                rs.getObject("quote_id", UUID.class),
                rs.getObject("rfq_vendor_id", UUID.class),
                rs.getInt("version_no"),
                rs.getObject("prev_quote_id", UUID.class),
                rs.getString("relation"),
                rs.getString("convert_status"),
                rs.getString("status"),
                rs.getBoolean("is_latest"),
                Boolean.TRUE.equals(rs.getObject("is_first_valid", Boolean.class)),
                rs.getString("vendor_quote_no"),
                rs.getString("raw_item_text"),
                support.parseAny(rs.getString("item_match")),
                rs.getBigDecimal("quoted_qty"),
                rs.getString("uom"),
                rs.getBigDecimal("final_amount"),
                rs.getBigDecimal("unit_price"),
                rs.getObject("delivery_date", LocalDate.class),
                rs.getObject("lead_time_days", Integer.class),
                rs.getString("lead_time_basis"),
                rs.getString("delivery_raw"),
                rs.getBigDecimal("moq"),
                rs.getString("price_terms"),
                rs.getString("payment_terms"),
                rs.getObject("valid_until", LocalDate.class),
                support.parseMap(rs.getString("field_status")),
                support.parseMap(rs.getString("source_locations")),
                QuoteSupport.textArray(rs, "missing_fields"));
    }

    private static ExtractResponse toExtractResponse(QuoteRow row) {
        return new ExtractResponse(
                row.vendorQuoteNo(),
                row.rawItemText(),
                row.itemMatch(),
                QuoteSupport.qty(row.quotedQty()),
                row.uom(),
                QuoteSupport.money(row.finalAmount()),
                QuoteSupport.money(row.unitPrice()),
                row.deliveryDate(),
                row.leadTimeDays(),
                row.leadTimeBasis(),
                row.deliveryRaw(),
                QuoteSupport.qty(row.moq()),
                row.priceTerms(),
                row.paymentTerms(),
                row.validUntil(),
                row.fieldStatus(),
                row.sourceLocations(),
                QuoteSupport.extractMismatches(row.fieldStatus()));
    }

    public record PatchFieldsRequest(List<FieldPatch> fields) {}

    public record FieldPatch(
            String name,
            String status,
            @JsonDeserialize(using = PatchValueDeserializer.class) Object value,
            String evidence) {}

    static final class PatchValueDeserializer extends ValueDeserializer<Object> {
        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) {
            return switch (p.currentToken()) {
                case VALUE_STRING -> p.getString();
                case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> p.getDecimalValue();
                case VALUE_TRUE -> Boolean.TRUE;
                case VALUE_FALSE -> Boolean.FALSE;
                case VALUE_NULL -> null;
                default -> {
                    p.skipChildren();
                    yield new Object();
                }
            };
        }
    }

    public record PatchFieldsResponse(
            UUID quoteId,
            Map<String, Object> fieldStatus,
            List<String> missingFields,
            String status) {}

    public record LateDecisionRequest(String decision, String reason) {}

    public record LateDecisionResponse(UUID quoteId, String lateDecision, String lateDecidedBy) {}

    public record ConfirmLatestQuoteRequest(UUID quoteId, String reason) {}

    public record ConfirmLatestQuoteResponse(UUID rfqVendorId, UUID latestQuoteId, String status) {}

    record ValidityResult(boolean valid, List<String> missingFields) {}

    private record LatestDecision(
            String status,
            boolean isLatest,
            boolean updateVendorAsLatest,
            boolean markVendorReview) {}

    private record VendorLatest(UUID latestQuoteId, String status) {}

    private record QuoteLineRef(UUID rfqVendorId, UUID lineId) {}

    private record ValidatedPatch(
            String name,
            String status,
            Object parsedValue,
            Object formattedValue,
            String evidence) {}

    private record ParsedValue(Object value, Object formatted) {}

    private record QuoteTarget(QuoteRow row, String lateDecision, OffsetDateTime receivedAt) {}

    /** rawDocId: 읽은 PDF. 회신에 PDF가 여러 개면 꼭 있어야 한다. */
    public record ExtractRequest(String mdStorageRef, UUID mailMessageId, UUID rawDocId) {

        public ExtractRequest(String mdStorageRef, UUID mailMessageId) {
            this(mdStorageRef, mailMessageId, null);
        }
    }

    public record ExtractResponse(
            String vendorQuoteNo,
            String rawItemText,
            Object itemMatch,
            String quotedQty,
            String uom,
            String finalAmount,
            String unitPrice,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String leadTimeBasis,
            String deliveryRaw,
            String moq,
            String priceTerms,
            String paymentTerms,
            LocalDate validUntil,
            Map<String, Object> fieldStatus,
            Map<String, Object> sourceLocations,
            List<Mismatch> mismatches) {}

    public record ConversionFailure(String code, String message) {}

    public record QuoteDetail(
            UUID quoteId,
            UUID rfqVendorId,
            int versionNo,
            UUID prevQuoteId,
            String relation,
            String convertStatus,
            @JsonInclude(JsonInclude.Include.NON_NULL) ConversionFailure conversionFailure,
            String status,
            boolean isLatest,
            boolean isFirstValid,
            String vendorQuoteNo,
            String rawItemText,
            Object itemMatch,
            String quotedQty,
            String uom,
            String finalAmount,
            String unitPrice,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String leadTimeBasis,
            String deliveryRaw,
            String moq,
            String priceTerms,
            String paymentTerms,
            LocalDate validUntil,
            Map<String, Object> fieldStatus,
            Map<String, Object> sourceLocations,
            List<String> missingFields,
            List<Mismatch> mismatches,
            UUID mailMessageId,
            UUID sourceDocId,
            boolean sourceSelectionRequired,
            List<SourceCandidate> sourceCandidates,
            List<BlockedAttachment> blockedAttachments) {}

    /** attachmentIndex: 원본을 여는 U-061의 첨부 번호 */
    public record SourceCandidate(UUID rawDocId, String name, int attachmentIndex) {}

    public record BlockedAttachment(String name, String reason) {}

    public record SourceSelectionRequest(UUID rawDocId) {}

    public record SourceSelectionResponse(UUID quoteId, UUID rawDocId, String status) {}

    private record MailRow(
            UUID mailMessageId,
            UUID rfqVendorId,
            String direction,
            String processStatus,
            String replyType,
            String attachments,
            OffsetDateTime receivedAt) {}

    private record VendorDeadline(OffsetDateTime replyDeadline, UUID lineId) {}

    private record PrevQuote(UUID quoteId, int versionNo) {}

    /** 견적의 원본 PDF와 그 회신의 첨부. */
    private record Source(
            UUID mailMessageId,
            UUID rawDocId,
            UUID mdRawDocId,
            List<Map<?, ?>> attachments,
            List<Map<?, ?>> pdfs,
            List<Map<?, ?>> blocked) {

        boolean selectionRequired() {
            return rawDocId == null && pdfs.size() > 1;
        }
    }

    private record LatestQuote(UUID quoteId, OffsetDateTime receivedAt) {}

    private record QuoteContext(
            UUID quoteId,
            UUID rfqVendorId,
            UUID mailMessageId,
            String status,
            String convertStatus,
            UUID purchaseRequestId,
            UUID lineId,
            OffsetDateTime receivedAt,
            String itemName,
            String erpItemCode,
            Object specs,
            BigDecimal basisQty,
            String basisUom) {}

    record QuoteRow(
            UUID quoteId,
            UUID rfqVendorId,
            int versionNo,
            UUID prevQuoteId,
            String relation,
            String convertStatus,
            String status,
            boolean isLatest,
            boolean isFirstValid,
            String vendorQuoteNo,
            String rawItemText,
            Object itemMatch,
            BigDecimal quotedQty,
            String uom,
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String leadTimeBasis,
            String deliveryRaw,
            BigDecimal moq,
            String priceTerms,
            String paymentTerms,
            LocalDate validUntil,
            Map<String, Object> fieldStatus,
            Map<String, Object> sourceLocations,
            List<String> missingFields) {}
}
