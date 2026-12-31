package com.venfit.backend.web;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 공개 웹을 읽는 도구 API. */
@RestController
@RequestMapping("/tools/v1/web")
class WebToolController {

    private final WebPages pages;

    WebToolController(WebPages pages) {
        this.pages = pages;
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
