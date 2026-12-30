package com.venfit.backend.agentclient;

import com.venfit.backend.common.Access;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/** 에이전트가 R-02를 받기 전에 켜면 작업이 모두 실패로 끝나므로 따로 켠다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "venfit.agent.runs-enabled", havingValue = "true")
@EnableScheduling
class AgentTasksConfiguration {

    @Bean
    AgentTasks agentTasks(
            Access access,
            JdbcClient jdbc,
            PlatformTransactionManager transactions,
            JsonMapper json,
            @Value("${AGENT_API_URL}") String agentUrl,
            @Value("${AGENT_API_TOKEN_FILE}") Path agentToken,
            @Value("${venfit.agent.run-tasks:}") String runTasks) {
        return new AgentTasks(
                access, jdbc, transactions, json, new AgentRuns(agentUrl, agentToken), runTasks);
    }
}
