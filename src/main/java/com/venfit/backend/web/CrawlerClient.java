package com.venfit.backend.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Data;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;

/** 웹 탐색 서비스(crawler). 주소 확인과 크기·시간 제한은 그쪽이 맡는다. */
interface CrawlerClient {

    @PostExchange("/crawler/v1/fetch")
    Data<Page> fetch(@RequestBody Target target);

    /** R-07 */
    @PostExchange("/crawler/v1/search")
    Data<Results> search(@RequestBody Search search);

    record Target(String url) {}

    /** url은 넘어간 뒤의 주소이고 사용자 정보와 # 뒤가 없다. content는 받은 원문, text는 뽑은 글이다. */
    record Page(String url, byte[] content, String text, Instant fetchedAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Search(String query, List<String> domainHints) {}

    record Results(List<Hit> results) {}

    record Hit(String url, String title, String snippet) {}
}
