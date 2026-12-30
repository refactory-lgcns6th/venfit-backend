package com.venfit.backend.agentclient;

import com.venfit.backend.quote.QuoteConverter;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** 견적 추출을 켜고 PDF_CONVERTER_URL과 전용 서비스 토큰 경로를 설정한 환경에서만 R-05 변환기를 등록한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "venfit.quote.extract-enabled", havingValue = "true")
@ConditionalOnExpression(
        "!'${PDF_CONVERTER_URL:}'.isBlank() && !'${PDF_CONVERTER_TOKEN_FILE:}'.isBlank()")
public class PdfQuoteConverterConfiguration {

    @Bean
    QuoteConverter pdfQuoteConverter(
            @Value("${PDF_CONVERTER_URL}") String converterUrl,
            @Value("${PDF_CONVERTER_TOKEN_FILE}") Path converterToken,
            JsonMapper json) {
        return new PdfQuoteConverter(converterUrl, converterToken, json);
    }
}
