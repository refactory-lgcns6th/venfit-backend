package com.venfit.erp.connector.dodam;

import com.venfit.erp.port.MailTokenAuthorizer;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;
import org.springframework.web.service.registry.ImportHttpServices;
import tools.jackson.databind.ObjectMapper;

@Configuration
@ConditionalOnProperty(name = "venfit.erp.connector", havingValue = "DODAM")
@ImportHttpServices(group = "dodam", types = DodamApi.class)
@ImportHttpServices(group = "dodam-quote", types = DodamQuoteApi.class)
class DodamConfig {

    static final String SITE_PATTERN = "[A-Za-z0-9_-]+";

    private final String siteCode;
    private final ZoneId timeZone;

    DodamConfig(
            @Value("${venfit.erp.site-code:}") String siteCode,
            @Value("${spring.http.serviceclient.dodam.base-url:}") String erpBaseUrl,
            @Value("${venfit.erp.time-zone:Asia/Seoul}") String timeZone) {
        Assert.state(
                siteCode != null && siteCode.matches(SITE_PATTERN), "올바른 ERP_SITE_CODE가 필요합니다.");
        Assert.state(erpBaseUrl != null && !erpBaseUrl.isBlank(), "ERP_BASE_URL이 필요합니다.");
        Assert.state(timeZone != null && !timeZone.isBlank(), "올바른 ERP_TIME_ZONE이 필요합니다.");
        this.siteCode = siteCode;
        this.timeZone = ZoneId.of(timeZone);
    }

    String siteCode() {
        return siteCode;
    }

    ZoneId timeZone() {
        return timeZone;
    }

    @Bean
    @ConditionalOnExpression(
            "'${venfit.auth.issuer:}'.isBlank() && '${venfit.auth.jwks-uri:}'.isBlank()")
    @ConditionalOnMissingBean(MailTokenAuthorizer.class)
    MailTokenAuthorizer dodamGatewayTokenAuthorizer(DodamApi dodam, ObjectMapper json) {
        return new DodamGatewayTokenAuthorizer(dodam, this, json);
    }
}
