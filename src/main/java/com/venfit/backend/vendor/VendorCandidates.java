package com.venfit.backend.vendor;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.search.ItemSearch;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** T-07. 검색어로 찾은 상품을 업체별로 묶는다. 영업 상태는 붙이기만 하고, 같은 품목인지와 적격성은 에이전트가 정한다. */
@Service
class VendorCandidates {

    /** specs는 명세에 있어 받지만 검색과 순서에 쓰지 않는다. */
    record Search(
            @NotNull UUID purchaseRequestLineId,
            @NotNull @Valid Specs specs,
            @NotEmpty List<@NotNull @Valid Term> terms,
            @NotBlank String embeddingModelId) {}

    record Specs(@NotNull List<String> category, @NotNull List<Object> specList) {}

    /** 벡터는 모델과 차원만 확인하고 순서에 섞지 않는다. */
    record Term(@NotBlank String text, @NotNull List<Double> embedding) {}

    record Item(
            long itemId, String rawName, @JsonInclude(JsonInclude.Include.NON_NULL) UUID termId) {}

    /** 사업자등록번호가 여러 개면 하나를 고르지 않고 번호와 영업 상태를 null로 둔다. */
    record Candidate(
            long vendorId,
            String businessRegNo,
            String bizStatus,
            Instant bizStatusAsOf,
            List<Item> matchedItems,
            double textScore) {}

    record Found(List<Candidate> candidates, Long distributionVersion) {}

    private record Row(
            long itemId,
            String rawName,
            long vendorId,
            String businessRegNo,
            String bizStatus,
            Instant bizStatusAsOf) {}

    private final RfqLines lines;
    private final ItemSearch items;
    private final JdbcClient jdbc;
    private final Access access;
    private final String modelId;
    private final int dimension;

    VendorCandidates(
            RfqLines lines,
            ItemSearch items,
            JdbcClient jdbc,
            Access access,
            @Value("${TERM_EMBEDDING_MODEL_ID:}") String modelId,
            @Value("${TERM_EMBEDDING_DIMENSION:1024}") int dimension) {
        this.lines = lines;
        this.items = items;
        this.jdbc = jdbc;
        this.access = access;
        this.modelId = modelId;
        this.dimension = dimension;
    }

    Found find(UUID headerLineId, Search request) {
        RfqLines.requireSameLine(headerLineId, request.purchaseRequestLineId());
        lines.get(headerLineId);
        requireSameModel(request);
        Map<Long, ItemSearch.Hit> hits =
                items.find(request.terms().stream().map(Term::text).toList()).stream()
                        .collect(Collectors.toMap(ItemSearch.Hit::itemId, Function.identity()));
        var vendors = new LinkedHashMap<Long, List<Row>>();
        rows(hits.keySet().toArray(Long[]::new)).stream()
                .filter(row -> !blank(row.rawName()))
                .sorted(
                        Comparator.comparingDouble((Row row) -> -hits.get(row.itemId()).score())
                                .thenComparingLong(Row::itemId)
                                .thenComparingLong(Row::vendorId))
                .forEach(row ->
                        vendors.computeIfAbsent(row.vendorId(), id -> new ArrayList<>()).add(row));
        // 상품을 점수 순으로 넣었으므로 업체도 가장 높은 상품의 순서다
        return new Found(
                vendors.values().stream().map(rows -> candidate(rows, hits)).toList(), version());
    }

    private void requireSameModel(Search request) {
        if (modelId.isBlank()) {
            throw new ApiException(ErrorCode.POLICY_UNAVAILABLE, "임베딩 모델이 설정되지 않았습니다.");
        }
        if (!modelId.equals(request.embeddingModelId())
                || request.terms().stream().anyMatch(t -> t.embedding().size() != dimension)) {
            throw new ApiException(ErrorCode.EMBEDDING_MODEL_MISMATCH, "임베딩 모델이나 차원이 중앙 정의와 다릅니다.");
        }
    }

    private static Candidate candidate(List<Row> rows, Map<Long, ItemSearch.Hit> hits) {
        Row best = rows.getFirst();
        return new Candidate(
                best.vendorId(),
                best.businessRegNo(),
                best.bizStatus(),
                best.bizStatusAsOf(),
                rows.stream()
                        .map(r -> new Item(r.itemId(), r.rawName(), hits.get(r.itemId()).termId()))
                        .toList(),
                hits.get(best.itemId()).score());
    }

    /** 상품과 공급 업체의 쌍마다 한 행. 업체를 모르는 상품은 빠진다. 미러에 색인이 거의 없어 표마다 한 번씩만 읽는다. */
    private List<Row> rows(Long[] itemIds) {
        return jdbc.sql(
                        """
                        WITH supplied AS (
                            SELECT DISTINCT listing_item_id, vendor_id FROM common_mirror.supply_relation
                            WHERE listing_item_id = ANY (:items) AND vendor_id IS NOT NULL
                        ), only_one AS (
                            SELECT vendor_id, min(registration_no) AS registration_no FROM common_mirror.business_registration
                            WHERE vendor_id IN (SELECT vendor_id FROM supplied) GROUP BY vendor_id HAVING count(*) = 1
                        ), latest AS (
                            SELECT DISTINCT ON (registration_no) registration_no, status_name, checked_at FROM common_mirror.business_status
                            WHERE registration_no IN (SELECT registration_no FROM only_one)
                            ORDER BY registration_no, checked_at DESC, business_status_id DESC
                        )
                        SELECT i.listing_item_id AS item_id, i.raw_item_name AS raw_name, s.vendor_id, o.registration_no AS business_reg_no,
                               l.status_name AS biz_status, l.checked_at AS biz_status_as_of
                        FROM supplied s JOIN common_mirror.listing_item i ON i.listing_item_id = s.listing_item_id
                        LEFT JOIN only_one o ON o.vendor_id = s.vendor_id LEFT JOIN latest l ON l.registration_no = o.registration_no
                        """)
                .param("items", itemIds)
                .query(Row.class)
                .list();
    }

    /** 이름이 없는 상품은 에이전트가 같은 품목인지 고를 수 없다. */
    private static boolean blank(String name) {
        return name == null
                || name.chars()
                        .allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c));
    }

    private Long version() {
        return jdbc.sql(
                        """
                        SELECT (value ->> 'bundle_version')::bigint FROM venfit.app_config
                        WHERE tenant_id = ? AND config_key = 'mirror/applied/aurora'\
                        """)
                .param(access.tenantId())
                .query(Long.class)
                .optional()
                .orElse(null);
    }
}
