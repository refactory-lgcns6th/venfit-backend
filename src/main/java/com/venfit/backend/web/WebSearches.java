package com.venfit.backend.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.Replies;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.json.JsonMapper;

/** T-11. 공개 웹을 검색해 주소와 제목, 요약을 준다. 실행 하나가 검색할 수 있는 횟수를 제한한다. */
@Service
class WebSearches {

    private static final Logger log = LoggerFactory.getLogger(WebSearches.class);

    /** http(s) 절대 주소와 그 호스트. java.net.URI는 공백이나 한글 도메인이 든 정상 주소를 읽지 못한다. */
    private static final Pattern ADDRESS =
            Pattern.compile(
                    "https?://(?:[^/?#]*@)?([\\p{L}\\p{M}\\p{N}._-]+|\\[[0-9a-f:.]+])(?::\\d*)?(?:[/?#].*)?",
                    Pattern.CASE_INSENSITIVE);

    record Found(List<Hit> results) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Hit(String url, String title, String snippet) {}

    private final CrawlerClient crawler;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final int limit;

    WebSearches(
            CrawlerClient crawler,
            Access access,
            JdbcClient jdbc,
            JsonMapper json,
            @Value("${venfit.web.search-limit}") int limit) {
        this.crawler = crawler;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.limit = limit;
    }

    /** 검색어와 주소의 경로, 제목, 요약에는 개인 정보가 있을 수 있어 로그에는 호스트만 남긴다. */
    Found search(UUID taskRunId, String query, List<String> domainHints) {
        try {
            count(taskRunId);
            Found found = new Found(ask(query, domainHints));
            log.info(
                    "웹 검색: task_run_id={}, result=OK, count={}, hosts={}",
                    taskRunId,
                    found.results().size(),
                    found.results().stream().map(hit -> host(hit.url())).distinct().toList());
            return found;
        } catch (ApiException e) {
            log.warn("웹 검색: task_run_id={}, result={}", taskRunId, e.code());
            throw e;
        }
    }

    /**
     * 부르기 전에 세어 바로 커밋하므로 실패한 검색도 횟수에 든다. 보류 뒤 재개나 채팅 재시도는 실행 번호가 같아 이어서 센다. 실행이 실패로 끝나면 result가 사유로
     * 바뀌지만 끝난 실행은 도구를 부를 수 없다.
     */
    private void count(UUID taskRunId) {
        // updated_at은 시작을 확인하지 못한 실행을 다시 넘기는 기준이라 바꾸지 않는다
        int counted =
                jdbc.sql(
                                """
                                UPDATE venfit.task_run
                                SET result = COALESCE(result, '{}') || jsonb_build_object('webSearchCount', COALESCE((result ->> 'webSearchCount')::int, 0) + 1)
                                WHERE tenant_id = ? AND task_run_id = ? AND COALESCE((result ->> 'webSearchCount')::int, 0) < ?\
                                """)
                        .params(access.tenantId(), taskRunId, limit)
                        .update();
        if (counted == 0) {
            throw new ApiException(
                    ErrorCode.SEARCH_LIMIT_REACHED, "이 작업에서 쓸 수 있는 웹 검색 횟수를 모두 썼습니다.");
        }
    }

    private List<Hit> ask(String query, List<String> domainHints) {
        try {
            var answer = crawler.search(new CrawlerClient.Search(query, domainHints));
            if (answer == null || answer.data() == null || answer.data().results() == null) {
                throw unavailable();
            }
            return answer.data().results().stream()
                    .filter(hit -> hit == null || host(hit.url()) != null)
                    .map(WebSearches::hit)
                    .toList();
        } catch (RestClientResponseException e) {
            throw WebPages.refused(
                    json,
                    e.getResponseBodyAsByteArray(),
                    List.of(ErrorCode.VALIDATION_FAILED),
                    unavailable());
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static Hit hit(CrawlerClient.Hit hit) {
        if (hit == null || hit.snippet() == null) {
            throw unavailable();
        }
        return new Hit(
                hit.url(),
                blank(hit.title()) ? null : Replies.safeText(hit.title()),
                Replies.safeText(hit.snippet()));
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    private static String host(String url) {
        var address = ADDRESS.matcher(url == null ? "" : url);
        return address.matches() ? address.group(1) : null;
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.SEARCH_UNAVAILABLE, "웹 검색 결과를 받지 못했습니다.");
    }
}
