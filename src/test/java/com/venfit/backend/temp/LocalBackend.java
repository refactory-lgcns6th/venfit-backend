package com.venfit.backend.temp;

import com.venfit.backend.BackendApplication;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.quote.QuoteExtractor;
import com.venfit.backend.quote.TestQuoteSupport;
import java.util.Set;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * 임시: 로그인 없이 로컬에서 띄운다. gradle bootTestRun. TEMP_ROLE 기본값은 BUYER. ERP 토큰은
 * --venfit.temp.token-url=http://127.0.0.1:8189/token 에서 받는다. 도담은 환경 변수 TEMP_BUYER=E2001과
 * --venfit.temp.reader=E0900을 준다. 채팅은 AGENT_API_URL이 없으면 MockAgent가 답한다.
 */
class LocalBackend {

    public static void main(String[] args) {
        Role role = Role.valueOf(System.getenv().getOrDefault("TEMP_ROLE", "BUYER"));
        TempCommon.user =
                new CurrentUser(System.getenv().getOrDefault("TEMP_BUYER", "P20101"), Set.of(role));
        if (System.getenv("AGENT_API_URL") == null) {
            System.setProperty("AGENT_API_URL", new MockAgent().url());
            System.setProperty("AGENT_API_TOKEN_FILE", MockAgent.tokenFile().toString());
        }
        System.setProperty("springdoc.api-docs.enabled", "true");
        SpringApplication.from(BackendApplication::main)
                .with(TempCommon.class, Extractor.class)
                .run(args);
    }

    /** 공동 시험 회신 형식만 읽는 추출기. */
    @TestConfiguration
    static class Extractor {

        @Bean
        @Primary
        QuoteExtractor quoteExtractor() {
            return (request, traceId) ->
                    new QuoteExtractor.Extracted(
                            TestQuoteSupport.parse(request.mailBody(), "mail"),
                            TestQuoteSupport.parse(request.markdown(), "pdf"));
        }
    }
}
