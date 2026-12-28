package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.FakeAdapter.Mail;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.mock.web.MockHttpServletResponse;

/** 첨부 저장, U-061, U-071 */
class DocumentTests extends RfqApiTest {

    static final byte[] MAIL =
            """
            Subject: RE
            MIME-Version: 1.0
            Content-Type: multipart/mixed; boundary=b

            --b
            Content-Type: application/octet-stream
            Content-Disposition: attachment; filename="run.exe"

            MZ
            --b
            Content-Type: application/pdf
            Content-Disposition: attachment; filename="=?UTF-8?B?6rKs7KCB7IScLnBkZg==?="

            %PDF-1.7 first
            --b
            Content-Type: application/pdf
            Content-Disposition: attachment; filename="second.pdf"

            %PDF-1.7 second
            --b--
            """
                    .getBytes(StandardCharsets.UTF_8);

    @Autowired ReplyCollector collector;
    @Autowired RfqLines lines;
    @Autowired Replies replies;
    @Autowired Access access;

    String mail;

    @BeforeEach
    void receive() {
        approve(draft(), key());
        ADAPTER.inbox.add(new Mail("7", "sales@v14.example", "1", MAIL));
        collector.collect();
        mail = value("SELECT mail_message_id FROM venfit.mail_message WHERE direction = 'IN'");
    }

    @Test
    void allowedPdfsAreStoredOnceAndDownloaded() throws Exception {
        jdbc.sql("UPDATE venfit.app_config SET value = '{\"cursor\": null}'").update();
        collector.collect();
        assertThat(count("raw_doc")).isEqualTo(3);
        assertThat(
                        value(
                                "SELECT count(DISTINCT d.sha256) FROM venfit.mail_message m, jsonb_array_elements(m.attachments) a"
                                        + " JOIN venfit.raw_doc d ON d.raw_doc_id = (a ->> 'rawDocId')::uuid"))
                .isEqualTo("2");
        assertThat(read("/api/v1/received-messages/" + mail).body().toString())
                .contains("견적서.pdf")
                .doesNotContain("rawDocId");
        assertThat(
                        read("/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq") + "/replies")
                                .body()
                                .toString())
                .contains("견적서.pdf")
                .doesNotContain("rawDocId");

        var first = file("1");
        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(first.getContentAsString()).isEqualTo("%PDF-1.7 first");
        assertThat(ContentDisposition.parse(first.getHeader("Content-Disposition")).getFilename())
                .isEqualTo("견적서.pdf");
        assertThat(first.getHeader("Content-Disposition")).startsWith("attachment");
        assertThat(first.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(first.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(first.getContentType()).isEqualTo("application/pdf");
        assertThat(file("2").getContentAsString()).isEqualTo("%PDF-1.7 second");
    }

    @Test
    void onlyAllowedFilesOfMyMailAreOpened() throws Exception {
        for (String index : new String[] {"0", "3", "-1", "x"}) {
            assertThat(file(index).getStatus()).as(index).isEqualTo(404);
        }
        jdbc.sql(
                        "UPDATE venfit.mail_message SET attachments = jsonb_set(attachments, '{1,scanStatus}', '\"CHECKING\"') WHERE direction = 'IN'")
                .update();
        assertThat(file("1").getStatus()).isEqualTo(423);
        assertThat(file("1").getContentAsString()).contains("SCAN_PENDING");
        login("P99999", Role.BUYER);
        assertThat(file("2").getStatus()).isEqualTo(404);
        login("P20101", Role.REQUESTER);
        assertThat(file("2").getStatus()).isEqualTo(403);
    }

    @Test
    void quoteSourceIsTheStoredPdfOrItsConversion() throws Exception {
        write("/tools/v1/received-messages/" + mail + "/classify", null, Map.of());
        String source = "/api/v1/quotes/" + value("SELECT quote_id FROM venfit.quote") + "/source";
        // PDF가 두 개라 고르기 전에는 원본이 없다.
        assertThat(open(source).getStatus()).isEqualTo(404);
        pickSecondPdf();
        var pdf = open(source);
        assertThat(pdf.getStatus()).isEqualTo(200);
        assertThat(pdf.getContentAsString()).isEqualTo("%PDF-1.7 second");
        assertThat(pdf.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(open(source + "?format=pdf").getContentAsString()).isEqualTo("%PDF-1.7 second");
        assertThat(open(source + "?format=md").getStatus()).isEqualTo(404);
        jdbc.sql(
                        "UPDATE venfit.quote SET md_raw_doc_id = (SELECT raw_doc_id FROM venfit.mail_message WHERE direction = 'IN')")
                .update();
        assertThat(open(source + "?format=md").getContentType()).startsWith("text/markdown");
        assertThat(read(source + "?format=doc").code()).isEqualTo("INVALID_QUERY");
        login("P99999", Role.BUYER);
        assertThat(open(source).getStatus()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(open(source).getStatus()).isEqualTo(403);
        login("P20101", Role.BUYER);
        jdbc.sql(
                        "UPDATE venfit.mail_message SET attachments = jsonb_set(attachments, '{2,scanStatus}', '\"BLOCKED\"') WHERE direction = 'IN'")
                .update();
        assertThat(open(source).getStatus()).isEqualTo(404);
        assertThat(open(source + "?format=md").getStatus()).isEqualTo(404);
    }

    @Test
    void aQuoteWhoseAttachmentIsUnknownIsNotOpened() throws Exception {
        write("/tools/v1/received-messages/" + mail + "/classify", null, Map.of());
        pickSecondPdf();
        jdbc.sql("UPDATE venfit.mail_message SET attachments = '[]' WHERE direction = 'IN'")
                .update();
        assertThat(
                        open("/api/v1/quotes/"
                                        + value("SELECT quote_id FROM venfit.quote")
                                        + "/source")
                                .getStatus())
                .isEqualTo(404);
    }

    @Test
    void unusableFileNamesAreReplacedAndOnlyKeptWhenAsked() {
        String part =
                "--b\nContent-Type: application/pdf\nContent-Disposition: attachment; filename=\"%s\"\n\n%%PDF-1.7\n";
        byte[] raw =
                ("Content-Type: multipart/mixed; boundary=b\n\n"
                                + part.formatted("a/..")
                                + part.formatted("a/")
                                + part.formatted("  ")
                                + part.formatted("x/ok.pdf")
                                + "--b--\n")
                        .getBytes(StandardCharsets.UTF_8);
        var text = new MailText(raw, true);
        assertThat(text.attachments())
                .extracting(MailText.Attachment::name)
                .containsExactly("이름 없음", "이름 없음", "이름 없음", "ok.pdf");
        assertThat(text.files()).hasSize(4);
        assertThat(new MailText(raw, false).files()).isEmpty();
    }

    /** S3를 쓰면 권한과 검사 상태를 본 뒤에만 서명 URL을 준다(U-061, U-071). */
    @Test
    void redirectsToTheBucketOnlyForAllowedFiles() throws Exception {
        var documents =
                new Documents(
                        lines, replies, S3AttachmentStoreTests.store(null), access, jdbc, json);
        var opened = documents.attachment(UUID.fromString(mail), 1);
        assertThat(opened.getStatusCode().value()).isEqualTo(302);
        assertThat(opened.getHeaders().getLocation().getHost())
                .isEqualTo("docs.s3.ap-northeast-2.amazonaws.com");
        assertThat(opened.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(opened.getBody()).isNull();
        write("/tools/v1/received-messages/" + mail + "/classify", null, Map.of());
        pickSecondPdf();
        UUID quote = UUID.fromString(value("SELECT quote_id FROM venfit.quote"));
        assertThat(documents.quote(quote, "pdf").getStatusCode().value()).isEqualTo(302);
        login("P99999", Role.BUYER);
        assertThatThrownBy(() -> documents.attachment(UUID.fromString(mail), 1))
                .isInstanceOf(ApiException.class);
        login("P20101", Role.BUYER);
        jdbc.sql(
                        "UPDATE venfit.mail_message SET attachments = jsonb_set(attachments, '{1,scanStatus}', '\"CHECKING\"') WHERE direction = 'IN'")
                .update();
        assertThatThrownBy(() -> documents.attachment(UUID.fromString(mail), 1))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.SCAN_PENDING));
    }

    private void pickSecondPdf() throws Exception {
        mvc.perform(
                        put("/api/v1/quotes/"
                                        + value("SELECT quote_id FROM venfit.quote")
                                        + "/source-selection")
                                .contentType("application/json")
                                .content(
                                        "{\"rawDocId\":\""
                                                + value(
                                                        "SELECT attachments #>> '{2,rawDocId}' FROM venfit.mail_message WHERE direction = 'IN'")
                                                + "\"}"))
                .andExpect(status().isOk());
    }

    private MockHttpServletResponse file(String index) throws Exception {
        return open("/api/v1/received-messages/" + mail + "/attachments/" + index);
    }

    private MockHttpServletResponse open(String path) throws Exception {
        return mvc.perform(get(path)).andReturn().getResponse();
    }
}
