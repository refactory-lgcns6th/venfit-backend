package com.venfit.crawler;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 백엔드만 부른다. 부른 쪽은 네임스페이스 정책이 막는다. */
@RestController
class PageController {

    record Target(@NotBlank String url) {}

    private final PageReadProcess pages;

    PageController(PageReadProcess pages) {
        this.pages = pages;
    }

    @PostMapping("/crawler/v1/fetch")
    Data<PageReader.Page> fetch(@Valid @RequestBody Target target) {
        return new Data<>(pages.read(target.url()));
    }
}
