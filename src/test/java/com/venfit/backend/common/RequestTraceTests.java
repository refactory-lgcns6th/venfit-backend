package com.venfit.backend.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.LoggingEvent;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.logging.logback.CorrelationIdConverter;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestTraceTests {

    @Test
    void setsGeneratedTraceIdAndClearsMdcEvenOnFailure() throws Exception {
        var filter = new RequestTrace();
        var request = new MockHttpServletRequest("GET", "/api/v1/me");
        request.addHeader(RequestTrace.HEADER, "00000000000000000000000000000000");
        var response = new MockHttpServletResponse();
        var inside = new AtomicReference<String>();

        filter.doFilter(request, response, (req, res) -> inside.set(MDC.get(RequestTrace.KEY)));

        assertThat(inside.get())
                .matches("[0-9a-f]{32}")
                .isNotEqualTo("00000000000000000000000000000000");
        assertThat(response.getHeaders(RequestTrace.HEADER)).containsExactly(inside.get());
        assertThat(MDC.get(RequestTrace.KEY)).isNull();

        var failingResponse = new MockHttpServletResponse();
        assertThatThrownBy(() ->
                        filter.doFilter(
                                request,
                                failingResponse,
                                (req, res) -> {
                                    throw new IllegalStateException("boom");
                                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(failingResponse.getHeader(RequestTrace.HEADER)).matches("[0-9a-f]{32}");
        assertThat(MDC.get(RequestTrace.KEY)).isNull();
    }

    @Test
    void localLoggingPatternIncludesTraceIdFromMdc() throws Exception {
        Properties local =
                PropertiesLoaderUtils.loadProperties(
                        new ClassPathResource("application-local.properties"));
        String correlation = local.getProperty("logging.pattern.correlation");
        assertThat(correlation).isNotBlank();

        var context = new LoggerContext();
        context.setMDCAdapter(MDC.getMDCAdapter());
        var layout = new PatternLayout();
        layout.setContext(context);
        layout.getInstanceConverterMap().put("correlationId", CorrelationIdConverter::new);
        layout.setPattern(correlation + "%m");
        layout.start();
        String trace = "a".repeat(32);
        try (var ignored = MDC.putCloseable(RequestTrace.KEY, trace)) {
            Logger logger = context.getLogger("test");
            var event = new LoggingEvent("test", logger, Level.INFO, "hello", null, null);
            assertThat(layout.doLayout(event)).isEqualTo("[" + trace + "] hello");
        } finally {
            layout.stop();
        }
    }
}
