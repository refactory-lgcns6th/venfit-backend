package com.venfit.backend.search;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;
import tools.jackson.databind.JsonNode;

/** Elasticsearch. 읽기만 한다. */
interface SearchClient {

    /** 검색마다 두 줄(머리, 본문)인 NDJSON을 보내고, 같은 순서로 답을 받는다. */
    @PostExchange(url = "/{index}/_msearch", contentType = MediaType.APPLICATION_NDJSON_VALUE)
    JsonNode search(@PathVariable String index, @RequestBody byte[] lines);
}
