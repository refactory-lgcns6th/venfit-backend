package com.venfit.crawler;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 백엔드만 부른다. 부른 쪽은 네임스페이스 정책이 막는다. */
@RestController
class PageController {

    record Target(@NotBlank String url) {}

    private final PageReads pages;

    PageController(PageReads pages) {
        this.pages = pages;
    }

    @PostMapping("/crawler/v1/fetch")
    Data<PageReader.Page> fetch(
            @Valid @RequestBody Target target,
            @RequestAttribute(FetchLimit.SLOT) FetchLimit.Slot slot) {
        return new Data<>(pages.read(target.url(), slot));
    }
}
