package com.venfit.crawler;

import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class PageControllerTests {

    static final String TRACE = "0123456789abcdef0123456789abcdef";

    @Autowired MockMvc mvc;

    @MockitoBean PageReads pages;

    @Test
    void givesTheOriginalAndTheText() throws Exception {
        byte[] content = "<p>핀</p>".getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.now();
        Mockito.when(pages.read(eq("http://shop.example/"), any()))
                .thenReturn(new PageReader.Page("http://shop.example/", content, "핀", now));
        mvc.perform(
                        post("/crawler/v1/fetch")
                                .contentType("application/json")
                                .header("X-Trace-Id", TRACE)
                                .content("{\"url\":\"http://shop.example/\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Trace-Id", TRACE))
                .andExpect(jsonPath("$.data.url").value("http://shop.example/"))
                .andExpect(jsonPath("$.data.text").value("핀"))
                .andExpect(jsonPath("$.data.fetchedAt").value(now.toString()))
                .andExpect(
                        jsonPath("$.data.content")
                                .value(Base64.getEncoder().encodeToString(content)));
    }

    @ParameterizedTest
    @CsvSource({
        "ADDRESS_BLOCKED, 422, VALIDATION_FAILED, url",
        "PAGE_NOT_FOUND, 404, NOT_FOUND, ",
        "TIMEOUT, 503, POLICY_UNAVAILABLE, "
    })
    void failuresUseTheCommonFormat(
            ReadFailure.Reason reason, int status, String code, String field) throws Exception {
        Mockito.when(pages.read(eq("http://shop.example/"), any()))
                .thenThrow(new ReadFailure(reason));
        mvc.perform(
                        post("/crawler/v1/fetch")
                                .contentType("application/json")
                                .header("X-Trace-Id", TRACE)
                                .content("{\"url\":\"http://shop.example/\"}"))
                .andExpect(status().is(status))
                .andExpect(jsonPath("$.error.code").value(code))
                .andExpect(jsonPath("$.error.traceId").value(TRACE))
                .andExpect(jsonPath("$.error.details.length()").value(field == null ? 0 : 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"url\":\" \"}", "{\"url\":", ""})
    void urlIsRequired(String body) throws Exception {
        mvc.perform(post("/crawler/v1/fetch").contentType("application/json").content(body))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.details[0]").value("url"))
                .andExpect(jsonPath("$.error.traceId").value(matchesPattern("[0-9a-f]{32}")));
    }

    @Test
    void answersHealthChecks() throws Exception {
        mvc.perform(get("/healthz")).andExpect(status().isOk());
        mvc.perform(get("/readyz")).andExpect(status().isOk());
    }
}
