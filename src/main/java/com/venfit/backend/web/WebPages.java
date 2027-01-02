package com.venfit.backend.web;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.Documents;
import com.venfit.backend.rfq.Replies;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** T-12. 웹 페이지를 읽어 원문을 보관하고, 본문은 지시가 아닌 자료로 감싸서 준다. */
@Service
class WebPages {

    record Fetched(
            String storageRef, String text, Instant fetchedAt, OutsideText.TrustLevel trustLevel) {}

    private final CrawlerClient crawler;
    private final Documents documents;
    private final JsonMapper json;

    WebPages(CrawlerClient crawler, Documents documents, JsonMapper json) {
        this.crawler = crawler;
        this.documents = documents;
        this.json = json;
    }

    Fetched fetch(String url) {
        CrawlerClient.Page page = read(url);
        String text = Replies.safeText(page.text());
        String ref = documents.addWebPage(page.url(), page.content(), text, page.fetchedAt());
        return new Fetched(
                ref,
                OutsideText.wrap(text, UUID.randomUUID().toString()),
                page.fetchedAt(),
                OutsideText.trustLevel(page.text()));
    }

    private CrawlerClient.Page read(String url) {
        try {
            var answer = crawler.fetch(new CrawlerClient.Target(url));
            CrawlerClient.Page page = answer == null ? null : answer.data();
            if (page == null
                    || page.url() == null
                    || page.content() == null
                    || page.text() == null
                    || page.fetchedAt() == null) {
                throw unavailable();
            }
            return page;
        } catch (RestClientResponseException e) {
            throw refused(
                    json,
                    e.getResponseBodyAsByteArray(),
                    List.of(
                            ErrorCode.VALIDATION_FAILED,
                            ErrorCode.NOT_FOUND,
                            ErrorCode.POLICY_UNAVAILABLE),
                    unavailable());
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    /** 웹 탐색 서비스가 정한 오류(passed)만 그대로 올린다. 나머지는 서비스 장애(otherwise)로 본다. */
    static ApiException refused(
            JsonMapper json, byte[] body, List<ErrorCode> passed, ApiException otherwise) {
        try {
            var error = json.readTree(body).path("error");
            String code = error.path("code").asString("");
            var details = new ArrayList<String>();
            error.path("details").forEach(d -> details.add(d.asString("")));
            for (ErrorCode known : passed) {
                if (known.name().equals(code)) {
                    return new ApiException(known, error.path("message").asString(""), details);
                }
            }
        } catch (JacksonException e) {
            // 아래에서 서비스 장애로 답한다
        }
        return otherwise;
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.POLICY_UNAVAILABLE, "웹 탐색 서비스의 응답을 확인하지 못했습니다.");
    }
}
