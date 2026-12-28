package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 회신 첨부(U-061)와 견적 원본·변환본(U-071) 내려받기. 담당과 검사 상태는 열 때마다 다시 확인한다. */
// shortcut: 파일 내용을 바로 준다. 고객사 전용 S3가 생기면 302와 5분짜리 서명 주소로 바꾼다.
@Service
public class Documents {

    private final RfqLines lines;
    private final Replies replies;
    private final AttachmentStore files;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    Documents(
            RfqLines lines,
            Replies replies,
            AttachmentStore files,
            Access access,
            JdbcClient jdbc,
            JsonMapper json) {
        this.lines = lines;
        this.replies = replies;
        this.files = files;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** U-061. index는 응답의 attachments 순서이고 0부터다. */
    ResponseEntity<byte[]> attachment(UUID mailMessageId, int index) {
        String stored = replies.visible(mailMessageId).attachments();
        JsonNode file = json.readTree(stored == null ? "[]" : stored).path(index);
        requireAllowed(file.path("scanStatus").asString(""));
        if (!file.hasNonNull("rawDocId")) {
            throw RfqLines.notFound();
        }
        return download(
                UUID.fromString(file.path("rawDocId").asString()),
                file.path("name").asString(),
                "application/pdf");
    }

    private record Source(
            UUID rawDocId, UUID mdRawDocId, UUID purchaseRequestLineId, String attachment) {}

    /** U-071. 변환본도 원본 첨부가 막혔거나 검사 상태를 모르면 열지 않는다. */
    public ResponseEntity<byte[]> quote(UUID quoteId, String format) {
        lines.buyer();
        if (!format.equals("pdf") && !format.equals("md")) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "format은 pdf나 md입니다.", List.of("format"));
        }
        Source source =
                jdbc.sql(
                                """
                                SELECT q.raw_doc_id, q.md_raw_doc_id, r.purchase_request_line_id,
                                       (SELECT a FROM jsonb_array_elements(m.attachments) a WHERE a ->> 'rawDocId' = q.raw_doc_id::text LIMIT 1) AS attachment
                                FROM venfit.quote q JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = q.rfq_vendor_id JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                                WHERE q.quote_id = ? AND q.tenant_id = ?\
                                """)
                        .params(quoteId, access.tenantId())
                        .query(Source.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        lines.owned(source.purchaseRequestLineId());
        UUID id = format.equals("pdf") ? source.rawDocId() : source.mdRawDocId();
        if (id == null || source.attachment() == null) {
            throw RfqLines.notFound();
        }
        requireAllowed(json.readTree(source.attachment()).path("scanStatus").asString(""));
        return download(
                id,
                "견적서." + format,
                format.equals("pdf") ? "application/pdf" : "text/markdown;charset=UTF-8");
    }

    private static void requireAllowed(String scanStatus) {
        if ("CHECKING".equals(scanStatus)) {
            throw new ApiException(ErrorCode.SCAN_PENDING, "첨부를 검사하고 있습니다. 잠시 뒤 다시 시도해 주세요.");
        }
        if (!"ALLOWED".equals(scanStatus)) {
            throw RfqLines.notFound();
        }
    }

    private ResponseEntity<byte[]> download(UUID rawDocId, String name, String type) {
        String key =
                jdbc.sql(
                                "SELECT storage_ref FROM venfit.raw_doc WHERE raw_doc_id = ? AND tenant_id = ?")
                        .params(rawDocId, access.tenantId())
                        .query(String.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        String disposition =
                ContentDisposition.attachment()
                        .filename(name, StandardCharsets.UTF_8)
                        .build()
                        .toString();
        var link = files.link(key, type, disposition);
        if (link.isPresent()) {
            return ResponseEntity.status(HttpStatus.FOUND)
                    .location(link.get())
                    .cacheControl(CacheControl.noStore())
                    .build();
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, type)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .body(files.read(key));
    }
}
