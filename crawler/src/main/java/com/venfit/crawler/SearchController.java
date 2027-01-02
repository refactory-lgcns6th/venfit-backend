package com.venfit.crawler;

import java.util.ArrayList;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
class SearchController {

    static final String PATH = "/crawler/v1/search";

    private final TavilySearch tavily;

    SearchController(TavilySearch tavily) {
        this.tavily = tavily;
    }

    @PostMapping(PATH)
    Data<TavilySearch.Results> search(
            @RequestBody JsonNode body, @RequestAttribute(FetchLimit.SLOT) FetchLimit.Slot slot) {
        String query = body.path("query").stringValue(null);
        List<String> domains = domains(body.path("domainHints"));
        var fields = new ArrayList<String>();
        if (query == null || query.isBlank() || query.codePointCount(0, query.length()) > 200) {
            fields.add("query");
        }
        if (domains == null) {
            fields.add("domainHints");
        }
        if (!fields.isEmpty()) {
            throw new InvalidSearch(fields);
        }
        return new Data<>(tavily.search(query, domains, slot));
    }

    private static List<String> domains(JsonNode hints) {
        if (hints.isMissingNode() || hints.isNull()) {
            return List.of();
        }
        if (!hints.isArray()) {
            return null;
        }
        var domains = new ArrayList<String>();
        for (JsonNode hint : hints) {
            String domain = TavilySearch.asciiDomain(hint.stringValue(null));
            if (domain == null) {
                return null;
            }
            domains.add(domain);
        }
        return domains;
    }

    static final class InvalidSearch extends RuntimeException {
        final List<String> fields;

        InvalidSearch(List<String> fields) {
            this.fields = fields;
        }
    }
}
