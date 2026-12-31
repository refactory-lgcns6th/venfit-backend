package com.venfit.backend.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

class ApiErrorsTests {

    private static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");

    private final MockMvc mvc =
            MockMvcBuilders.standaloneSetup(new Sample())
                    .setControllerAdvice(new ApiErrors())
                    .build();

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                "VALIDATION_FAILED | rawDocId                | [{\"field\":\"rawDocId\"}]",
                "VALIDATION_FAILED | judgments.round         | [{\"field\":\"round\"}]",
                "VALIDATION_FAILED | subject,body,subject    | [{\"field\":\"subject\"},{\"field\":\"body\"}]",
                "MISSING_REQUIRED  | specs                   | [{\"field\":\"specs\"}]",
                "VALIDATION_FAILED | ``                      | []",
                "INVALID_QUERY     | limit                   | [\"limit\"]",
                "ERP_NOT_READY     | RFQ_NOT_PUBLISHED       | [\"RFQ_NOT_PUBLISHED\"]"
            })
    void onlyInputErrorsListFieldObjects(ErrorCode code, String details, String expected)
            throws Exception {
        assertThat(details(post("/throw").param("code", code.name()).param("details", details)))
                .isEqualTo(expected);
    }

    @Test
    void nestedBodyErrorsNameTheLastFieldAndTheLine() throws Exception {
        assertThat(
                        body(
                                """
                                {"lines":[{"purchaseRequestLineId":"%s","name":" ","specs":[{"specName":""}]},{"name":" "},null],"ids":[null]}\
                                """
                                        .formatted(LINE)))
                .contains(
                        "{\"field\":\"name\",\"lineId\":\"" + LINE + "\"}",
                        "{\"field\":\"specName\",\"lineId\":\"" + LINE + "\"}",
                        "{\"field\":\"name\"}",
                        "{\"field\":\"lines\"}",
                        "{\"field\":\"ids\"}");
    }

    @Test
    void missingHeaderIsNamedAndUnreadableBodyIsNot() throws Exception {
        assertThat(details(post("/body").contentType("application/json").content("{}")))
                .isEqualTo("[{\"field\":\"X-Pr-Line-Id\"}]");
        assertThat(body("{")).isEqualTo("[]");
    }

    @Test
    void unreadableBodyNamesTheLastRequestField() throws Exception {
        assertThat(body("{\"versionNo\":2147483648}")).isEqualTo("[{\"field\":\"versionNo\"}]");
        assertThat(body("{\"ids\":[\"bad-uuid\"]}")).isEqualTo("[{\"field\":\"ids\"}]");
        assertThat(body("{\"links\":{\"private-key\":\"bad-uuid\"}}"))
                .isEqualTo("[{\"field\":\"links\"}]");
        assertThat(body("{\"lines\":[{\"specs\":[{\"specName\":{\"private\":\"value\"}}]}]}"))
                .isEqualTo("[{\"field\":\"specName\"}]");
        assertThat(body("17")).isEqualTo("[]");
    }

    private String body(String content) throws Exception {
        return details(
                post("/body")
                        .header("X-Pr-Line-Id", LINE)
                        .contentType("application/json")
                        .content(content));
    }

    private String details(MockHttpServletRequestBuilder request) throws Exception {
        String body = mvc.perform(request).andReturn().getResponse().getContentAsString();
        return new JsonMapper().readTree(body).path("error").path("details").toString();
    }

    record Body(
            List<@NotNull @Valid Line> lines,
            List<@NotNull UUID> ids,
            Integer versionNo,
            Map<String, UUID> links) {}

    record Line(UUID purchaseRequestLineId, @NotBlank String name, List<@Valid Spec> specs)
            implements LineInput {}

    record Spec(@NotBlank String specName) {}

    @RestController
    static class Sample {

        @PostMapping("/throw")
        void fail(@RequestParam ErrorCode code, @RequestParam List<String> details) {
            throw new ApiException(code, "x", details);
        }

        @PostMapping("/body")
        void body(@RequestHeader("X-Pr-Line-Id") UUID line, @Valid @RequestBody Body body) {}
    }
}
