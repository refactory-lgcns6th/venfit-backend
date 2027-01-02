package com.venfit.backend.agentclient;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.Hashes;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 구매요청별 모델 사용량과 한도(T-24, T-33, U-112). 구매요청이 없는 일반 질문은 그 실행 안에서만 센다. */
@Service
public class ModelUsage {

    /** 추천 누적 시간(recommendationTimeSec)에 넣는 작업. */
    private static final Set<String> RECOMMENDATIONS =
            Set.of("VENDOR_RECOMMEND", "RECOMMEND_MORE", "RECOMMEND_RERUN", "EVIDENCE_COLLECT");

    private static final String TEXT = "[^\\x00]*";

    /** 한 호출의 누적 토큰. 캐시분은 input_tokens에 들어 있지 않다. */
    private static final String INPUT =
            "COALESCE(u.input_tokens, 0)::bigint + COALESCE(u.cache_read_tokens, 0) + COALESCE(u.cache_write_tokens, 0)";

    private static final String COST = "COALESCE(u.cost_usd, u.estimated_cost_usd)";

    private final JdbcClient jdbc;
    private final Access access;
    private final RunFinishes finishes;
    private final JsonMapper json;
    private final TransactionTemplate tx;

    ModelUsage(
            JdbcClient jdbc,
            Access access,
            RunFinishes finishes,
            JsonMapper json,
            PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.access = access;
        this.finishes = finishes;
        this.json = json;
        this.tx = new TransactionTemplate(txManager);
    }

    enum Status {
        STARTED,
        PASS,
        FORMAT_ERROR,
        CHECK_FAILED,
        ERROR
    }

    /** STARTED면 예약이고, 나머지는 예약한 행의 결과다. */
    record Entry(
            Status status,
            UUID llmUsageId,
            @Pattern(regexp = TEXT) String agent,
            @Pattern(regexp = TEXT) String judgmentName,
            @Pattern(regexp = TEXT) String modelId,
            @Pattern(regexp = "LOW|MID|HIGH") String modelTier,
            Integer modelPolicyVersion,
            @Pattern(regexp = TEXT) String region,
            @Min(0) @Max(2) Integer failoverStage,
            Boolean isFallbackModel,
            @Pattern(regexp = TEXT) String promptVersion,
            @Pattern(regexp = TEXT) String inputHash,
            List<@NotNull @Pattern(regexp = TEXT) String> fieldsUsed,
            @Min(0) @Max(2) Integer retryCount,
            @PositiveOrZero @DecimalMax("9999") BigDecimal estimatedCostUsd,
            @PositiveOrZero Integer estimatedInputTokens,
            @PositiveOrZero Integer maxOutputTokens,
            @PositiveOrZero Integer inputTokens,
            @PositiveOrZero Integer outputTokens,
            @PositiveOrZero Integer cacheReadTokens,
            @PositiveOrZero Integer cacheWriteTokens,
            @PositiveOrZero @DecimalMax("9999") BigDecimal costUsd,
            @PositiveOrZero Integer latencyMs,
            @Pattern(regexp = TEXT) String errorType) {}

    record Recorded(UUID llmUsageId, Status status) {}

    record Budget(
            Remaining remaining, List<ModelRemaining> perModel, MetadataCalls metadataCalls) {}

    record Remaining(long calls, long tokens, BigDecimal costUsd, long timeSec) {}

    record ModelRemaining(String modelId, long calls, long tokens, BigDecimal costUsd) {}

    // T-10은 설정 유무와 관계없이 품목행마다 세 번까지 허용한다.
    private static final long METADATA_LIMIT = 3;

    record MetadataCalls(UUID purchaseRequestLineId, int used, Long limit) {}

    record ModelTotal(
            String modelId,
            long callCount,
            long inputTokens,
            long outputTokens,
            BigDecimal costUsd,
            @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime limitReachedAt) {}

    record Summary(
            List<ModelTotal> perModel,
            BigDecimal totalCostUsd,
            JsonNode limits,
            List<MetadataCalls> metadataCalls,
            boolean stopped,
            @JsonInclude(JsonInclude.Include.NON_NULL) String stopReason) {}

    private record Scope(UUID requestId, UUID lineId) {}

    private record ModelLimit(long calls, long tokens, BigDecimal costUsd) {

        boolean reached(long usedCalls, long usedTokens, BigDecimal usedCost) {
            return usedCalls >= calls || usedTokens >= tokens || usedCost.compareTo(costUsd) >= 0;
        }
    }

    private record Limits(
            Map<String, ModelLimit> perModel,
            BigDecimal totalCostUsd,
            long recommendationTimeSec,
            long concurrentCalls,
            long maxInputTokensPerCall) {}

    private record Used(String modelId, long calls, long tokens, BigDecimal costUsd, long running) {

        static final Used NONE = new Used(null, 0, 0, BigDecimal.ZERO, 0);
    }

    private record Call(
            String modelId,
            long input,
            long output,
            BigDecimal costUsd,
            boolean costKnown,
            long calls,
            OffsetDateTime at) {}

    private record Line(UUID purchaseRequestLineId, int used) {}

    private record Reserved(UUID llmUsageId, String requestHash) {}

    /** T-24 */
    Budget budget(ToolRun run, UUID requestId, UUID lineId) {
        Scope scope = scope(run, requestId, lineId);
        Limits limits = limits();
        Map<String, Used> used = used(scope.requestId(), run.taskRunId());
        List<ModelRemaining> models =
                limits.perModel().entrySet().stream()
                        .map(e -> {
                            ModelLimit limit = e.getValue();
                            Used now = used.getOrDefault(e.getKey(), Used.NONE);
                            return new ModelRemaining(
                                    e.getKey(),
                                    Math.max(0, limit.calls() - now.calls()),
                                    Math.max(0, limit.tokens() - now.tokens()),
                                    limit.costUsd().subtract(now.costUsd()).max(BigDecimal.ZERO));
                        })
                        .toList();
        MetadataCalls metadata =
                scope.lineId() == null
                        ? null
                        : jdbc.sql(
                                        "SELECT meta_agent_calls FROM venfit.purchase_request_line WHERE purchase_request_line_id = ? AND tenant_id = ?")
                                .params(scope.lineId(), access.tenantId())
                                .query(Integer.class)
                                .optional()
                                .map(n -> new MetadataCalls(scope.lineId(), n, METADATA_LIMIT))
                                .orElse(null);
        return new Budget(
                new Remaining(
                        models.stream().mapToLong(ModelRemaining::calls).min().orElse(0),
                        models.stream().mapToLong(ModelRemaining::tokens).min().orElse(0),
                        limits.totalCostUsd().subtract(total(used)).max(BigDecimal.ZERO),
                        Math.max(
                                0,
                                limits.recommendationTimeSec()
                                        - recommendationSeconds(scope.requestId()))),
                models,
                metadata);
    }

    /** U-044. 한도 설정을 읽을 수 없는 경우에는 재추천을 접수한다. */
    public void requireRerunBudget(UUID requestId) {
        Limits limits;
        try {
            limits = limits();
        } catch (ApiException e) {
            if (e.code() == ErrorCode.POLICY_UNAVAILABLE) {
                return;
            }
            throw e;
        }
        Map<String, Used> used = used(requestId, null);
        if (total(used).compareTo(limits.totalCostUsd()) >= 0
                || recommendationSeconds(requestId) >= limits.recommendationTimeSec()
                || limits.perModel().entrySet().stream()
                        .allMatch(e -> {
                            Used now = used.getOrDefault(e.getKey(), Used.NONE);
                            return e.getValue().reached(now.calls(), now.tokens(), now.costUsd());
                        })) {
            throw new ApiException(ErrorCode.USAGE_LIMIT_REACHED, "모델 사용 한도를 다 썼습니다.");
        }
    }

    /** T-33 */
    Recorded record(ToolRun run, UUID requestId, UUID lineId, String idempotencyKey, Entry entry) {
        if (entry.status() == null) {
            throw invalid(List.of("status"));
        }
        return entry.status() == Status.STARTED
                ? reserve(run, scope(run, requestId, lineId), idempotencyKey, entry)
                : settle(run, entry);
    }

    private Recorded reserve(ToolRun run, Scope scope, String idempotencyKey, Entry entry) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw invalid(List.of("Idempotency-Key"));
        }
        String key = RfqLines.key(idempotencyKey);
        Map<String, Object> required = new LinkedHashMap<>();
        required.put("agent", entry.agent());
        required.put("judgmentName", entry.judgmentName());
        required.put("modelId", entry.modelId());
        required.put("modelTier", entry.modelTier());
        required.put("modelPolicyVersion", entry.modelPolicyVersion());
        required.put("region", entry.region());
        required.put("promptVersion", entry.promptVersion());
        required.put("inputHash", entry.inputHash());
        required.put("estimatedCostUsd", entry.estimatedCostUsd());
        required.put("estimatedInputTokens", entry.estimatedInputTokens());
        required.put("maxOutputTokens", entry.maxOutputTokens());
        List<String> missing =
                required.entrySet().stream()
                        .filter(e -> e.getValue() == null || e.getValue().toString().isBlank())
                        .map(Map.Entry::getKey)
                        .toList();
        if (!missing.isEmpty()) {
            throw invalid(missing);
        }
        BigDecimal estimate = entry.estimatedCostUsd().setScale(6, RoundingMode.UP);
        String requestHash = reservationHash(scope, entry, estimate);
        var stopped = new ArrayList<String>();
        // 한도에 걸리면 실행을 멈춘 기록은 남겨야 하므로 커밋한 뒤에 거절한다
        UUID id =
                tx.execute(s -> {
                    // 같은 구매요청의 예약을 한 줄로 세운다. 동시에 와도 모두 같은 합계를 본다
                    jdbc.sql(
                                    scope.requestId() == null
                                            ? "SELECT 1 FROM venfit.task_run WHERE task_run_id = ? AND tenant_id = ? FOR UPDATE"
                                            : "SELECT 1 FROM venfit.purchase_request WHERE purchase_request_id = ? AND tenant_id = ? FOR NO KEY UPDATE")
                            .params(
                                    scope.requestId() == null ? run.taskRunId() : scope.requestId(),
                                    access.tenantId())
                            .query(Integer.class)
                            .single();
                    Optional<UUID> existing = findReserved(run, key, requestHash);
                    if (existing.isPresent()) {
                        return existing.get();
                    }
                    if (!jdbc.sql(
                                    "SELECT status = 'RUNNING' FROM venfit.task_run WHERE task_run_id = ? AND tenant_id = ?")
                            .params(run.taskRunId(), access.tenantId())
                            .query(Boolean.class)
                            .single()) {
                        throw notRunning();
                    }
                    if ("CHAT".equals(run.task())) {
                        String priorStop =
                                jdbc.sql(
                                                "SELECT payload ->> 'limitStopReason' FROM venfit.task_run WHERE task_run_id = ? AND tenant_id = ?")
                                        .params(run.taskRunId(), access.tenantId())
                                        .query(String.class)
                                        .optional()
                                        .orElse(null);
                        if (priorStop != null) {
                            stopped.add(priorStop);
                            return null;
                        }
                    }
                    Limits limits = limits();
                    ModelLimit limit = limits.perModel().get(entry.modelId());
                    if (limit == null) {
                        throw unavailable();
                    }
                    Map<String, Used> used = used(scope.requestId(), run.taskRunId());
                    String reason =
                            exceeded(
                                    limit,
                                    limits,
                                    used.getOrDefault(entry.modelId(), Used.NONE),
                                    total(used),
                                    estimate,
                                    entry,
                                    RECOMMENDATIONS.contains(run.task())
                                            ? recommendationSeconds(scope.requestId())
                                            : -1);
                    if (reason != null) {
                        stopped.add(reason);
                        // 채팅은 답변으로 끝난다. 실행은 RUNNING으로 두되 같은 실행의 후속 호출은 모두 막는다
                        if ("CHAT".equals(run.task())) {
                            jdbc.sql(
                                            "UPDATE venfit.task_run SET payload = COALESCE(payload, '{}'::jsonb) || jsonb_build_object('limitStopReason', ?), updated_at = now() WHERE task_run_id = ? AND tenant_id = ?")
                                    .params(reason, run.taskRunId(), access.tenantId())
                                    .update();
                        } else {
                            finishes.finish(run.taskRunId(), RunFinishes.Status.STOPPED, reason);
                        }
                        return null;
                    }
                    if (used.values().stream().mapToLong(Used::running).sum()
                            >= limits.concurrentCalls()) {
                        return null; // 앞선 호출이 끝나면 다시 부를 수 있어 실행은 멈추지 않는다
                    }
                    return insert(run, scope, entry, estimate, key, requestHash)
                            .or(() -> findReserved(run, key, requestHash))
                            .orElseThrow(ModelUsage::notRunning);
                });
        if (id == null) {
            throw new ApiException(
                    ErrorCode.USAGE_LIMIT_REACHED, "구매요청의 모델 사용 한도에 도달했습니다.", stopped);
        }
        return new Recorded(id, Status.STARTED);
    }

    /** 정산 후에는 예상 토큰이 실제 값으로 바뀌므로 최초 예약 요청 전체의 정규화 해시를 별도로 보존한다. */
    private String reservationHash(Scope scope, Entry entry, BigDecimal estimate) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("purchaseRequestId", scope.requestId());
        canonical.put("purchaseRequestLineId", scope.lineId());
        canonical.put("agent", entry.agent());
        canonical.put("judgmentName", entry.judgmentName());
        canonical.put("modelId", entry.modelId());
        canonical.put("modelTier", entry.modelTier());
        canonical.put("modelPolicyVersion", entry.modelPolicyVersion());
        canonical.put("region", entry.region());
        canonical.put("failoverStage", Objects.requireNonNullElse(entry.failoverStage(), 0));
        canonical.put("isFallbackModel", Boolean.TRUE.equals(entry.isFallbackModel()));
        canonical.put("promptVersion", entry.promptVersion());
        canonical.put("inputHash", entry.inputHash());
        canonical.put("fieldsUsed", entry.fieldsUsed());
        canonical.put("retryCount", Objects.requireNonNullElse(entry.retryCount(), 0));
        canonical.put("estimatedCostUsd", estimate.toPlainString());
        canonical.put("estimatedInputTokens", entry.estimatedInputTokens());
        canonical.put("maxOutputTokens", entry.maxOutputTokens());
        return Hashes.sha256(json.writeValueAsString(canonical).getBytes(StandardCharsets.UTF_8));
    }

    private Optional<UUID> findReserved(ToolRun run, String key, String requestHash) {
        return jdbc.sql(
                        """
                        SELECT llm_usage_id, request_hash FROM venfit.llm_usage
                        WHERE tenant_id = ? AND task_run_id = ? AND request_key = ?
                        """)
                .params(access.tenantId(), run.taskRunId(), key)
                .query(Reserved.class)
                .optional()
                .map(existing -> {
                    if (!Objects.equals(existing.requestHash(), requestHash)) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 모델 호출을 예약했습니다.");
                    }
                    return existing.llmUsageId();
                });
    }

    /** 이 호출을 더하면 넘는 한도의 stop_reason. 없으면 null이다. 추천 작업이 아니면 seconds는 음수다. */
    private static String exceeded(
            ModelLimit limit,
            Limits limits,
            Used used,
            BigDecimal total,
            BigDecimal estimate,
            Entry entry,
            long seconds) {
        if (used.calls() >= limit.calls()) {
            return "MODEL_CALL_LIMIT";
        }
        long estimatedTokens = (long) entry.estimatedInputTokens() + entry.maxOutputTokens();
        if (entry.estimatedInputTokens() > limits.maxInputTokensPerCall()
                || used.tokens() >= limit.tokens()
                || estimatedTokens > limit.tokens() - used.tokens()) {
            return "TOKEN_LIMIT";
        }
        if (used.costUsd().compareTo(limit.costUsd()) >= 0
                || used.costUsd().add(estimate).compareTo(limit.costUsd()) > 0) {
            return "COST_LIMIT";
        }
        if (total.compareTo(limits.totalCostUsd()) >= 0
                || total.add(estimate).compareTo(limits.totalCostUsd()) > 0) {
            return "PR_BUDGET";
        }
        return seconds >= limits.recommendationTimeSec() ? "TIME_LIMIT" : null;
    }

    private Optional<UUID> insert(
            ToolRun run,
            Scope scope,
            Entry entry,
            BigDecimal estimate,
            String key,
            String requestHash) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.llm_usage (tenant_id, task_run_id, purchase_request_id, purchase_request_line_id, judgment_name, agent, model_id, model_tier,
                            model_policy_version, region, failover_stage, is_fallback_model, prompt_version, input_hash, fields_used, retry_count, estimated_cost_usd,
                            input_tokens, output_tokens, request_key, request_hash, status)
                        SELECT t.tenant_id, t.task_run_id, :request::uuid, :line::uuid, :judgment, :agent, :model, :tier,
                            :policy, :region, :failover, :fallback, :prompt, :hash, CAST(:fields AS text[]), :retry, :estimate,
                            :estimatedInput, :maxOutput, :requestKey, :requestHash, 'STARTED'
                        FROM venfit.task_run t WHERE t.task_run_id = :run AND t.tenant_id = :tenant AND t.status = 'RUNNING'
                        ON CONFLICT (tenant_id, task_run_id, request_key) DO NOTHING
                        RETURNING llm_usage_id
                        """)
                .param("request", scope.requestId())
                .param("line", scope.lineId())
                .param("judgment", entry.judgmentName())
                .param("agent", entry.agent())
                .param("model", entry.modelId())
                .param("tier", entry.modelTier())
                .param("policy", entry.modelPolicyVersion())
                .param("region", entry.region())
                .param("failover", Objects.requireNonNullElse(entry.failoverStage(), 0))
                .param("fallback", Boolean.TRUE.equals(entry.isFallbackModel()))
                .param("prompt", entry.promptVersion())
                .param("hash", entry.inputHash())
                .param(
                        "fields",
                        entry.fieldsUsed() == null
                                ? null
                                : entry.fieldsUsed().toArray(String[]::new))
                .param("retry", Objects.requireNonNullElse(entry.retryCount(), 0))
                .param("estimate", estimate)
                .param("estimatedInput", entry.estimatedInputTokens())
                .param("maxOutput", entry.maxOutputTokens())
                .param("requestKey", key)
                .param("requestHash", requestHash)
                .param("run", run.taskRunId())
                .param("tenant", access.tenantId())
                .query(UUID.class)
                .optional();
    }

    /** 결과는 한 번만 적는다. 같은 내용으로 다시 보내면 그대로 답한다. */
    private Recorded settle(ToolRun run, Entry entry) {
        if (entry.llmUsageId() == null) {
            throw invalid(List.of("llmUsageId"));
        }
        String values =
                "(:status, :input::int, :output::int, :read::int, :write::int, :cost::numeric, :latency::int, :error::text)";
        String columns =
                "(status, input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, cost_usd, latency_ms, error_type)";
        String mine =
                " WHERE tenant_id = :tenant AND task_run_id = :run AND llm_usage_id = :id AND ";
        if (settling(
                                "UPDATE venfit.llm_usage SET updated_at = now(), "
                                        + columns
                                        + " = "
                                        + values
                                        + mine
                                        + "status = 'STARTED'",
                                run,
                                entry)
                        .update()
                == 0) {
            Boolean same =
                    settling(
                                    "SELECT "
                                            + columns
                                            + " IS NOT DISTINCT FROM "
                                            + values
                                            + " FROM venfit.llm_usage"
                                            + mine
                                            + "true",
                                    run,
                                    entry)
                            .query(Boolean.class)
                            .optional()
                            .orElseThrow(ModelUsage::notFound);
            if (!same) {
                throw new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "이미 결과를 기록한 호출입니다.");
            }
        }
        return new Recorded(entry.llmUsageId(), entry.status());
    }

    private JdbcClient.StatementSpec settling(String sql, ToolRun run, Entry entry) {
        return jdbc.sql(sql)
                .param("status", entry.status().name())
                .param("input", entry.inputTokens())
                .param("output", entry.outputTokens())
                .param("read", entry.cacheReadTokens())
                .param("write", entry.cacheWriteTokens())
                .param(
                        "cost",
                        entry.costUsd() == null
                                ? null
                                : entry.costUsd().setScale(6, RoundingMode.HALF_UP))
                .param("latency", entry.latencyMs())
                .param("error", entry.errorType())
                .param("tenant", access.tenantId())
                .param("run", run.taskRunId())
                .param("id", entry.llmUsageId());
    }

    /** U-112 */
    Summary summary(UUID requestId) {
        var user = access.currentUser();
        boolean all = user.roles().contains(Role.ADMIN) || user.roles().contains(Role.OPERATOR);
        if (!all && !user.roles().contains(Role.BUYER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "접근 권한이 없습니다.");
        }
        jdbc.sql(
                        "SELECT 1 FROM venfit.purchase_request WHERE purchase_request_id = ? AND tenant_id = ? AND (? OR buyer_emp_no = ?)")
                .params(requestId, access.tenantId(), all, user.empNo())
                .query(Integer.class)
                .optional()
                .orElseThrow(ModelUsage::notFound);
        JsonNode value = config();
        Map<String, ModelLimit> perModel = perModel(value);
        var totals = new LinkedHashMap<String, ModelTotal>();
        var unknownCost = new HashSet<String>();
        // 예약 시점에 횟수와 예상 비용을 더하고 정산 시점에 실제 토큰과 비용 차액만 반영한다.
        jdbc.sql(
                        """
                        SELECT u.model_id, e.input, e.output, e.cost_usd, u.cost_usd IS NOT NULL AS cost_known,
                               e.calls, e.event_at AS "at"
                        FROM venfit.llm_usage u CROSS JOIN LATERAL (
                            SELECT u.created_at AS event_at, 1 AS calls, 0::bigint AS input, 0::bigint AS output,
                                   u.estimated_cost_usd AS cost_usd
                            UNION ALL
                            SELECT u.updated_at, 0, %s, COALESCE(u.output_tokens, 0), %s - u.estimated_cost_usd
                            WHERE u.status <> 'STARTED'
                        ) e
                        WHERE u.tenant_id = ? AND u.purchase_request_id = ? AND u.status <> 'BLOCKED'
                        ORDER BY e.event_at, u.llm_usage_id, e.calls DESC
                        """
                                .formatted(INPUT, COST))
                .params(access.tenantId(), requestId)
                .query(Call.class)
                .list()
                .forEach(c -> {
                    if (!c.costKnown()) {
                        unknownCost.add(c.modelId());
                    }
                    totals.compute(c.modelId(), (key, sum) -> add(sum, c, perModel));
                });
        // 예상 비용은 한도 계산에만 쓴다. 실제 비용을 모르는 호출이 있으면 U-111처럼 null로 보여 준다
        unknownCost.forEach(m ->
                totals.computeIfPresent(
                        m,
                        (k, t) ->
                                new ModelTotal(
                                        k,
                                        t.callCount(),
                                        t.inputTokens(),
                                        t.outputTokens(),
                                        null,
                                        t.limitReachedAt())));
        BigDecimal cost =
                unknownCost.isEmpty()
                        ? totals.values().stream()
                                .map(ModelTotal::costUsd)
                                .reduce(BigDecimal.ZERO, BigDecimal::add)
                        : null;
        List<MetadataCalls> metadata =
                jdbc
                        .sql(
                                "SELECT purchase_request_line_id, meta_agent_calls AS used FROM venfit.purchase_request_line WHERE purchase_request_id = ? AND tenant_id = ? ORDER BY line_no")
                        .params(requestId, access.tenantId())
                        .query(Line.class)
                        .list()
                        .stream()
                        .map(l ->
                                new MetadataCalls(
                                        l.purchaseRequestLineId(), l.used(), METADATA_LIMIT))
                        .toList();
        String reason = stopReason(requestId);
        return new Summary(
                List.copyOf(totals.values()),
                cost,
                value.isMissingNode() ? null : value,
                metadata,
                reason != null,
                reason);
    }

    private static ModelTotal add(ModelTotal sum, Call call, Map<String, ModelLimit> perModel) {
        long calls = (sum == null ? 0 : sum.callCount()) + call.calls();
        long input = (sum == null ? 0 : sum.inputTokens()) + call.input();
        long output = (sum == null ? 0 : sum.outputTokens()) + call.output();
        BigDecimal cost = sum == null ? call.costUsd() : sum.costUsd().add(call.costUsd());
        OffsetDateTime reached = sum == null ? null : sum.limitReachedAt();
        ModelLimit limit = perModel.get(call.modelId());
        if (reached == null && limit != null && limit.reached(calls, input + output, cost)) {
            reached = call.at();
        }
        return new ModelTotal(call.modelId(), calls, input, output, cost, reached);
    }

    /**
     * 한도 때문에 멈춘 채 남은 작업의 사유. 품목행과 대상이 같은 작업을 나중에 끝마쳤으면 멈춘 것이 아니다. 추천은 재추천(RECOMMEND_RERUN)으로도 다시
     * 끝낸다.
     */
    private String stopReason(UUID requestId) {
        return jdbc.sql(
                        """
                        WITH runs AS (
                        SELECT t.purchase_request_line_id, replace(t.task, 'RECOMMEND_RERUN', 'VENDOR_RECOMMEND') AS task,
                               CASE t.task
                                   WHEN 'REINQUIRY_DRAFT' THEN t.payload -> 'rfqVendorId'
                                   WHEN 'NEGOTIATION_DRAFT' THEN t.payload -> 'draftId'
                                   WHEN 'LEGAL_REVIEW' THEN t.payload -> 'draftId'
                                   WHEN 'FINAL_REVIEW' THEN t.payload -> 'quoteComparisonId'
                                   WHEN 'QUOTE_EXTRACT' THEN jsonb_build_array(t.payload -> 'quoteId', t.payload -> 'rawDocId')
                                   ELSE vendor.id
                               END AS target, t.status, t.stop_reason, t.ended_at, t.task_run_id
                        FROM venfit.task_run t
                        -- 여러 업체를 한 번에 요청해도 중단 해제는 완료한 업체에만 적용한다.
                        LEFT JOIN LATERAL jsonb_array_elements(
                            CASE WHEN t.task IN ('REMINDER_DRAFT', 'NOTICE_DRAFT', 'RFQ_DRAFT', 'NEGO_TARGET')
                                THEN t.payload -> 'rfqVendorIds' END) vendor(id) ON true
                        WHERE t.tenant_id = :tenant AND t.ended_at IS NOT NULL
                          AND (t.purchase_request_id = :request
                               OR t.purchase_request_line_id IN (SELECT l.purchase_request_line_id FROM venfit.purchase_request_line l WHERE l.purchase_request_id = :request))
                          AND (t.status = 'STOPPED' AND t.stop_reason IN ('MODEL_CALL_LIMIT', 'TOKEN_LIMIT', 'COST_LIMIT', 'PR_BUDGET', 'TIME_LIMIT')
                               OR t.status = 'DONE')
                        )
                        SELECT last.stop_reason FROM (
                            SELECT DISTINCT ON (purchase_request_line_id, task, target) status, stop_reason, ended_at
                            FROM runs ORDER BY purchase_request_line_id, task, target, ended_at DESC, task_run_id) last
                        WHERE last.status = 'STOPPED' ORDER BY last.ended_at DESC LIMIT 1
                        """)
                .param("tenant", access.tenantId())
                .param("request", requestId)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    /** 실행에 연결된 대상이 먼저다. 헤더의 대상은 도구 앞단이 확인했다. */
    private Scope scope(ToolRun run, UUID requestId, UUID lineId) {
        return jdbc.sql(
                        """
                        SELECT COALESCE(t.purchase_request_id, l.purchase_request_id, :request::uuid) AS request_id, l.purchase_request_line_id AS line_id
                        FROM venfit.task_run t LEFT JOIN venfit.purchase_request_line l
                          ON l.purchase_request_line_id = COALESCE(t.purchase_request_line_id, :line::uuid) AND l.tenant_id = t.tenant_id
                        WHERE t.task_run_id = :run AND t.tenant_id = :tenant
                        """)
                .param("request", requestId)
                .param("line", lineId)
                .param("run", run.taskRunId())
                .param("tenant", access.tenantId())
                .query(Scope.class)
                .single();
    }

    private Map<String, Used> used(UUID requestId, UUID taskRunId) {
        return jdbc
                .sql(
                        "SELECT u.model_id, count(*) AS calls, sum("
                                + INPUT
                                + " + COALESCE(u.output_tokens, 0))::bigint AS tokens, sum("
                                + COST
                                + ") AS cost_usd, count(*) FILTER (WHERE u.status = 'STARTED' AND t.status = 'RUNNING') AS running"
                                + " FROM venfit.llm_usage u JOIN venfit.task_run t ON t.task_run_id = u.task_run_id"
                                + " WHERE u.tenant_id = :tenant AND u.status <> 'BLOCKED' AND "
                                + (requestId == null
                                        ? "u.task_run_id = :id AND u.purchase_request_id IS NULL"
                                        : "u.purchase_request_id = :id")
                                + " GROUP BY u.model_id")
                .param("tenant", access.tenantId())
                .param("id", requestId == null ? taskRunId : requestId)
                .query(Used.class)
                .list()
                .stream()
                .collect(Collectors.toMap(Used::modelId, u -> u));
    }

    private static BigDecimal total(Map<String, Used> used) {
        return used.values().stream().map(Used::costUsd).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private long recommendationSeconds(UUID requestId) {
        if (requestId == null) {
            return 0;
        }
        return jdbc.sql(
                        """
                        SELECT COALESCE(sum(
                            COALESCE((t.payload ->> 'elapsedSeconds')::double precision, 0) +
                            CASE WHEN t.started_at IS NOT NULL
                                THEN GREATEST(0, extract(epoch FROM COALESCE(t.ended_at, now()) - t.started_at))
                                ELSE 0 END), 0)::bigint
                        FROM venfit.task_run t
                        WHERE t.tenant_id = :tenant AND t.task IN (:tasks)
                          AND (t.purchase_request_id = :request
                               OR t.purchase_request_line_id IN (SELECT l.purchase_request_line_id FROM venfit.purchase_request_line l WHERE l.purchase_request_id = :request))
                        """)
                .param("tenant", access.tenantId())
                .param("tasks", RECOMMENDATIONS)
                .param("request", requestId)
                .query(Long.class)
                .single();
    }

    /** 값이 빠졌거나 형식이 다르면 한도를 알 수 없으므로 막는다. 초기 시험값으로 대신하지 않는다. */
    private Limits limits() {
        JsonNode value = config();
        Map<String, ModelLimit> perModel = perModel(value);
        BigDecimal total = money(value.path("totalCostUsd"));
        Long seconds = count(value.path("recommendationTimeSec"));
        Long concurrent = count(value.path("concurrentCalls"));
        Long maxInput = count(value.path("maxInputTokensPerCall"));
        Long metadata = count(value.path("metadataCalls"));
        if (perModel.isEmpty()
                || total == null
                || seconds == null
                || concurrent == null
                || maxInput == null
                || metadata == null) {
            throw unavailable();
        }
        return new Limits(perModel, total, seconds, concurrent, maxInput);
    }

    private JsonNode config() {
        return jdbc.sql(
                        "SELECT value::text FROM venfit.app_config WHERE config_key = 'limits' AND tenant_id = ?")
                .param(access.tenantId())
                .query(String.class)
                .optional()
                .map(json::readTree)
                .orElseGet(json::missingNode);
    }

    /** 필수 한도가 모두 있는 모델만 넣는다. */
    private static Map<String, ModelLimit> perModel(JsonNode value) {
        var models = new LinkedHashMap<String, ModelLimit>();
        value.path("perModel")
                .properties()
                .forEach(e -> {
                    Long calls = count(e.getValue().path("calls"));
                    Long tokens = count(e.getValue().path("tokens"));
                    BigDecimal cost = money(e.getValue().path("costUsd"));
                    if (calls != null && tokens != null && cost != null) {
                        models.put(e.getKey(), new ModelLimit(calls, tokens, cost));
                    }
                });
        return models;
    }

    private static Long count(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0
                ? node.longValue()
                : null;
    }

    private static BigDecimal money(JsonNode node) {
        return node.isString() && node.stringValue().matches("\\d{1,12}(\\.\\d{1,12})?")
                ? new BigDecimal(node.stringValue())
                : null;
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.POLICY_UNAVAILABLE, "모델 사용 한도가 설정되지 않아 부를 수 없습니다.");
    }

    private static ApiException notRunning() {
        return new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "진행 중인 실행이 아닙니다.");
    }

    private static ApiException invalid(List<String> fields) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "입력값을 확인해 주세요.", fields);
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.");
    }
}
