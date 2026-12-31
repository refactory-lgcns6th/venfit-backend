package com.venfit.backend.web;

import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.support.RestClientHttpServiceGroupConfigurer;
import org.springframework.web.service.registry.ImportHttpServices;

@Configuration
@ImportHttpServices(group = "crawler", types = CrawlerClient.class)
class CrawlerClientConfig {

    @Bean
    RestClientHttpServiceGroupConfigurer crawlerGroup() {
        return groups ->
                groups.filterByName("crawler")
                        .forEachClient((group, client) ->
                                client.requestInterceptor((request, body, next) -> {
                                    String trace = MDC.get("trace_id");
                                    if (trace != null) {
                                        request.getHeaders().set("X-Trace-Id", trace);
                                    }
                                    return next.execute(request, body);
                                }));
    }
}
