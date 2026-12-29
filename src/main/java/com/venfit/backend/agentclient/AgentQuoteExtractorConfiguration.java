package com.venfit.backend.agentclient;

import com.venfit.backend.quote.QuoteExtractor;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** 견적 추출을 켜고 AGENT_API_URL과 서비스 토큰 경로를 설정한 환경에서만 R-04 추출기를 등록한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "venfit.quote.extract-enabled", havingValue = "true")
@ConditionalOnExpression("!'${AGENT_API_URL:}'.isBlank() && !'${AGENT_API_TOKEN_FILE:}'.isBlank()")
public class AgentQuoteExtractorConfiguration {

    @Bean
    QuoteExtractor agentQuoteExtractor(
            @Value("${AGENT_API_URL}") String agentUrl,
            @Value("${AGENT_API_TOKEN_FILE}") Path agentToken,
            JsonMapper json) {
        return new AgentQuoteExtractor(agentUrl, agentToken, json);
    }
}
