package com.venfit.backend.agentclient;

import com.venfit.backend.common.Access;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 에이전트가 종료를 알리지 못한 추천 실행을 마감한다. */
@Component
@EnableScheduling
public class StaleRecommendationRuns {

    private static final Logger log = LoggerFactory.getLogger(StaleRecommendationRuns.class);

    private static final String EXPIRED =
            """
            t.tenant_id = :tenant AND t.status = 'RUNNING'
              AND t.task IN ('VENDOR_RECOMMEND', 'RECOMMEND_RERUN', 'EVIDENCE_COLLECT')
              AND t.started_at < now() - make_interval(mins => :minutes)
            """;

    private final Access access;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final int minutes;

    StaleRecommendationRuns(
            Access access,
            JdbcClient jdbc,
            PlatformTransactionManager transactions,
            @Value("${venfit.agent.recommendation-timeout-minutes:30}") String configuredMinutes) {
        this.access = access;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.minutes = Integer.parseInt(configuredMinutes);
        if (minutes <= 0) {
            throw new IllegalArgumentException(
                    "AGENT_RECOMMENDATION_TIMEOUT_MINUTES must be positive");
        }
    }

    // 전달을 끈 뒤에도 이미 시작한 실행은 마감해야 한다.
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void expire() {
        UUID tenant = access.tenantId();
        var expired =
                jdbc.sql("SELECT t.task_run_id FROM venfit.task_run t WHERE " + EXPIRED)
                        .param("tenant", tenant)
                        .param("minutes", minutes)
                        .query(UUID.class)
                        .list();
        for (UUID run : expired) {
            try {
                tx.executeWithoutResult(status -> expire(tenant, run));
            } catch (RuntimeException e) {
                log.error(
                        "추천 실행 마감 실패 task_run_id={} reason={}", run, e.getClass().getSimpleName());
            }
        }
    }

    private void expire(UUID tenant, UUID run) {
        // 보류와 완료 처리처럼 품목행, 실행, 평가 순으로 잠근다.
        RunFinishes.lockLine(jdbc, tenant, run);
        int changed =
                jdbc.sql(
                                """
                                UPDATE venfit.task_run t SET status = 'FAILED',
                                    result = '{"reason":"FINISH_TIMEOUT","timedOut":true}'::jsonb,
                                    ended_at = now(), updated_at = now()
                                WHERE t.task_run_id = :run AND
                                """
                                        + EXPIRED)
                        .param("run", run)
                        .param("tenant", tenant)
                        .param("minutes", minutes)
                        .update();
        if (changed == 1) {
            RunFinishes.cleanUp(jdbc, run);
        }
    }
}
