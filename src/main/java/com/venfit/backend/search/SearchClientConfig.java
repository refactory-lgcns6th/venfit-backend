package com.venfit.backend.search;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.support.RestClientHttpServiceGroupConfigurer;
import org.springframework.web.service.registry.ImportHttpServices;

@Configuration
@ImportHttpServices(group = "search", types = SearchClient.class)
class SearchClientConfig {

    /** 노트북의 Elasticsearch에는 계정이 없다. */
    @Bean
    RestClientHttpServiceGroupConfigurer searchGroup(
            @Value("${ELASTICSEARCH_USERNAME:}") String username,
            @Value("${ELASTICSEARCH_PASSWORD:}") String password) {
        return groups -> {
            if (!username.isEmpty()) {
                groups.filterByName("search")
                        .forEachClient((group, client) ->
                                client.defaultHeaders(
                                        headers -> headers.setBasicAuth(username, password)));
            }
        };
    }
}
