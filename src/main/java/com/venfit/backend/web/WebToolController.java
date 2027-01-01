package com.venfit.backend.web;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 공개 웹을 검색하고 읽는 도구 API. */
@RestController
@RequestMapping("/tools/v1/web")
class WebToolController {

    private final WebSearches searches;
    private final WebPages pages;

    WebToolController(WebSearches searches, WebPages pages) {
        this.searches = searches;
        this.pages = pages;
    }

    record Search(@NotBlank @Size(max = 200) String query, List<@NotBlank String> domainHints) {}

    /** T-11 */
    @ToolCallers(value = Agent.METADATA, systemTasks = "VENDOR_RECOMMEND")
    @PostMapping("/search")
    Data<WebSearches.Found> search(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @Valid @RequestBody Search request) {
        return new Data<>(searches.search(run.taskRunId(), request.query(), request.domainHints()));
    }

    record Fetch(@NotBlank String url) {}

    /** T-12 */
    @ToolCallers(value = Agent.METADATA, systemTasks = "VENDOR_RECOMMEND")
    @PostMapping("/fetch")
    Data<WebPages.Fetched> fetch(
            @RequestHeader("X-Pr-Line-Id") UUID lineId, @Valid @RequestBody Fetch request) {
        return new Data<>(pages.fetch(request.url()));
    }
}
