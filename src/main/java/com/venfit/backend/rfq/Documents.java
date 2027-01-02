package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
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

    /** 권한을 보지 않으므로 백엔드 작업에서만 쓴다. */
    public byte[] content(UUID rawDocId) {
        return files.read(storageRef(rawDocId));
    }

    /** 원본 PDF의 Markdown 변환본. 다시 변환해 내용이 달라져도 앞 견적판의 변환본을 덮어쓰지 않게 이름에 내용의 해시를 붙인다. */
    public UUID addMarkdown(UUID rawDocId, String markdown) {
        byte[] content = markdown.getBytes(StandardCharsets.UTF_8);
        String hash = Hashes.sha256(content);
        String key = storageRef(rawDocId) + "-md-" + hash;
        files.save(key, content);
        return jdbc.sql(
                        """
                        INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at) VALUES (?, ?, ?, ?, now())
                        ON CONFLICT (tenant_id, document_key) DO UPDATE SET sha256 = excluded.sha256 RETURNING raw_doc_id\
                        """)
                .params(access.tenantId(), key, key, hash)
                .query(UUID.class)
                .single();
    }

    /**
     * T-12. 웹 페이지의 원문과 뽑은 글. 발췌를 글과 대조할 수 있게 나란히 두고 원문의 저장 이름을 돌려준다. 주소와 원문, 뽑은 글이 같으면 처음 기록을 쓴다.
     */
    public String addWebPage(String url, byte[] content, String text, Instant capturedAt) {
        String hash = Hashes.sha256(content);
        byte[] extracted = text.getBytes(StandardCharsets.UTF_8);
        String key =
                "web-"
                        + Hashes.sha256(
                                (url + "\n" + hash + "\n" + Hashes.sha256(extracted))
                                        .getBytes(StandardCharsets.UTF_8));
        files.save(key + "-text", extracted);
        files.save(key, content);
        jdbc.sql(
                        """
                        INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, source_url, captured_at) VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, document_key) DO NOTHING\
                        """)
                .params(access.tenantId(), key, key, hash, url, capturedAt.atOffset(ZoneOffset.UTC))
                .update();
        return key;
    }

    /** T-12가 도구 응답에서 보여 준 본문 안에서 발췌를 확인한다. */
    public WebDocument requireWebExcerpt(String sourceUrl, String storageRef, String snippet) {
        if (sourceUrl == null
                || sourceUrl.isBlank()
                || storageRef == null
                || !storageRef.matches("web-[0-9a-f]{64}")
                || snippet == null
                || snippet.codePoints().filter(Character::isLetterOrDigit).limit(5).count() < 5) {
            throw missingWebEvidence();
        }
        WebDocument document =
                jdbc.sql(
                                """
                                SELECT raw_doc_id, source_url FROM venfit.raw_doc
                                WHERE tenant_id = ? AND document_key = ? AND storage_ref = ?
                                """)
                        .params(access.tenantId(), storageRef, storageRef)
                        .query(WebDocument.class)
                        .optional()
                        .filter(doc -> doc.sourceUrl() != null && !doc.sourceUrl().isBlank())
                        .orElseThrow(Documents::missingWebEvidence);
        String text = new String(files.read(storageRef + "-text"), StandardCharsets.UTF_8);
        if (!Replies.safeText(text).contains(snippet)) {
            throw missingWebEvidence();
        }
        return document;
    }

    public record WebDocument(UUID rawDocId, String sourceUrl) {}

    private static ApiException missingWebEvidence() {
        return new ApiException(ErrorCode.EVIDENCE_REQUIRED, "웹 원문에서 출처와 발췌를 확인할 수 없습니다.");
    }

    private String storageRef(UUID rawDocId) {
        return jdbc.sql(
                        "SELECT storage_ref FROM venfit.raw_doc WHERE raw_doc_id = ? AND tenant_id = ?")
                .params(rawDocId, access.tenantId())
                .query(String.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    private ResponseEntity<byte[]> download(UUID rawDocId, String name, String type) {
        String key = storageRef(rawDocId);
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
