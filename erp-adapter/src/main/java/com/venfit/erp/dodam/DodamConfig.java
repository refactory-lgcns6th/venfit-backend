package com.venfit.erp.dodam;

import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;
import org.springframework.web.service.registry.ImportHttpServices;

@Configuration
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "DODAM")
@ImportHttpServices(group = "dodam", types = DodamApi.class)
@ImportHttpServices(group = "dodam-quote", types = DodamQuoteApi.class)
@ImportHttpServices(group = "mailpit", types = MailpitApi.class)
class DodamConfig {

    static final String SITE_PATTERN = "[A-Za-z0-9_-]+";
    static final String EMAIL_PATTERN = "[^\\s,<>@]+@[^\\s,<>@]+";

    private final String siteCode;
    private final String mailAddress;
    private final ZoneId timeZone;

    DodamConfig(
            @Value("${venfit.erp.site-code:}") String siteCode,
            @Value("${venfit.mail.address:}") String mailAddress,
            @Value("${spring.http.serviceclient.dodam.base-url:}") String erpBaseUrl,
            @Value("${spring.http.serviceclient.mailpit.base-url:}") String mailpitBaseUrl,
            @Value("${venfit.erp.time-zone:Asia/Seoul}") String timeZone) {
        Assert.state(
                siteCode != null && siteCode.matches(SITE_PATTERN), "올바른 ERP_SITE_CODE가 필요합니다.");
        Assert.state(
                mailAddress != null && mailAddress.matches(EMAIL_PATTERN),
                "올바른 MAIL_ADDRESS가 필요합니다.");
        Assert.state(erpBaseUrl != null && !erpBaseUrl.isBlank(), "ERP_BASE_URL이 필요합니다.");
        Assert.state(
                mailpitBaseUrl != null && !mailpitBaseUrl.isBlank(), "MAILPIT_BASE_URL이 필요합니다.");
        Assert.state(timeZone != null && !timeZone.isBlank(), "올바른 ERP_TIME_ZONE이 필요합니다.");
        this.siteCode = siteCode;
        this.mailAddress = mailAddress;
        this.timeZone = ZoneId.of(timeZone);
    }

    String siteCode() {
        return siteCode;
    }

    String mailAddress() {
        return mailAddress;
    }

    ZoneId timeZone() {
        return timeZone;
    }
}
