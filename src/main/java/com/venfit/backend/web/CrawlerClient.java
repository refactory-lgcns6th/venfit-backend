package com.venfit.backend.web;

import com.venfit.backend.common.Data;
import java.time.Instant;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;

/** 웹 탐색 서비스(crawler). 주소 확인과 크기·시간 제한은 그쪽이 맡는다. */
interface CrawlerClient {

    @PostExchange("/crawler/v1/fetch")
    Data<Page> fetch(@RequestBody Target target);

    record Target(String url) {}

    /** url은 넘어간 뒤의 주소이고 사용자 정보와 # 뒤가 없다. content는 받은 원문, text는 뽑은 글이다. */
    record Page(String url, byte[] content, String text, Instant fetchedAt) {}
}
