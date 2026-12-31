package com.venfit.backend.negotiation;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** 법령 검색 도구(T-19). 질의와 거래 사실은 로그에 남기지 않는다. */
@RestController
class LegalSearch {

    private static final int LIMIT = 5;

    /** Titan Text Embeddings V2가 받는 가장 긴 글자 수. */
    private static final int MAX_TEXT = 50_000;

    private final JdbcClient jdbc;
    private final Embeddings embeddings;
    private final JsonMapper json;

    LegalSearch(JdbcClient jdbc, Embeddings embeddings, JsonMapper json) {
        this.jdbc = jdbc;
        this.embeddings = embeddings;
        this.json = json;
    }

    record Search(@NotBlank String query, @NotNull Map<String, Object> facts) {}

    record Clause(
            UUID legalChunkId,
            String articleNo,
            String docTitle,
            String docVersion,
            String excerpt,
            LocalDate effectiveDate) {}

    record Found(List<Clause> clauses) {}

    /** 지금 쓰이는 조문을 가까운 순서로 준다. shortcut: 관련이 적은 조문도 다섯 개까지 나온다, 실제 자료로 유사도를 재면 하한을 둔다. */
    @ToolCallers(Agent.NEGOTIATION)
    @PostMapping("/tools/v1/legal/search")
    Data<Found> search(
            @RequestHeader("X-Pr-Line-Id") UUID lineId, @Valid @RequestBody Search request) {
        String facts = request.facts().isEmpty() ? "" : json.writeValueAsString(request.facts());
        String text = facts.isEmpty() ? request.query() : request.query() + "\n" + facts;
        if (text.length() > MAX_TEXT) {
            List<String> fields = new ArrayList<>();
            if (request.query().length() > MAX_TEXT) {
                fields.add("query");
            }
            if (facts.length() > MAX_TEXT) {
                fields.add("facts");
            }
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "검색할 내용이 너무 깁니다.", fields);
        }
        int stored =
                jdbc.sql(
                                """
                                SELECT atttypmod FROM pg_attribute
                                WHERE attrelid = 'venfit.legal_chunk'::regclass AND attname = 'embedding'\
                                """)
                        .query(Integer.class)
                        .single();
        return new Data<>(
                new Found(
                        jdbc.sql(
                                        """
                                        SELECT legal_chunk_id, article_no, doc_title, doc_version, content AS excerpt, effective_date
                                        FROM venfit.legal_chunk WHERE is_active ORDER BY embedding <=> ?::vector LIMIT ?\
                                        """)
                                .params(embeddings.embed(text, stored), LIMIT)
                                .query(Clause.class)
                                .list()));
    }
}
