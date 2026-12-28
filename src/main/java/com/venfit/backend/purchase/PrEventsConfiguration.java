package com.venfit.backend.purchase;

import com.venfit.backend.agentclient.AgentRuns;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.Tasks;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("PR_EVENTS_QUEUE_URL")
@EnableScheduling
class PrEventsConfiguration {

    @Bean
    SqsClient prEventsSqsClient() {
        return SqsClient.builder()
                .httpClientBuilder(
                        UrlConnectionHttpClient.builder()
                                .connectionTimeout(Duration.ofSeconds(3))
                                .socketTimeout(Duration.ofSeconds(5)))
                .overrideConfiguration(config ->
                        config.apiCallTimeout(Duration.ofSeconds(12))
                                .apiCallAttemptTimeout(Duration.ofSeconds(5)))
                .build();
    }

    @Bean
    PrRegisteredWorkflow prRegisteredWorkflow(
            Access access,
            JdbcClient jdbc,
            Tasks tasks,
            PlatformTransactionManager transactions,
            JsonMapper json,
            SqsClient sqs,
            @Value("${PR_EVENTS_QUEUE_URL}") String queueUrl,
            @Value("${AGENT_API_URL}") String agentUrl,
            @Value("${AGENT_API_TOKEN_FILE}") Path agentToken,
            @Value("${venfit.auth.erp}") String erpSystem) {
        return new PrRegisteredWorkflow(
                access,
                jdbc,
                tasks,
                transactions,
                json,
                sqs,
                queueUrl,
                new AgentRuns(agentUrl, agentToken),
                erpSystem);
    }
}
