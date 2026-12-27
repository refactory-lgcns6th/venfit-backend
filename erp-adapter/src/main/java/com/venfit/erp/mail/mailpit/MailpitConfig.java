package com.venfit.erp.mail.mailpit;

import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;
import org.springframework.web.service.registry.ImportHttpServices;

@Configuration
@ConditionalOnExpression(
        "'MAILPIT'.equals('${venfit.mail.connector:}') || ('${venfit.mail.connector:}'.isEmpty() && 'DODAM'.equals('${venfit.erp.connector:}'))")
@ImportHttpServices(group = "mailpit", types = MailpitApi.class)
class MailpitConfig {

    static final String EMAIL_PATTERN = "[^\\s,<>@]+@[^\\s,<>@]+";

    private final String mailAddress;
    private final ZoneId timeZone;

    MailpitConfig(
            @Value("${venfit.mail.address:}") String mailAddress,
            @Value("${spring.http.serviceclient.mailpit.base-url:}") String mailpitBaseUrl,
            @Value("${venfit.erp.time-zone:Asia/Seoul}") String timeZone) {
        Assert.state(
                mailAddress != null && mailAddress.matches(EMAIL_PATTERN),
                "올바른 MAIL_ADDRESS가 필요합니다.");
        Assert.state(
                mailpitBaseUrl != null && !mailpitBaseUrl.isBlank(), "MAILPIT_BASE_URL이 필요합니다.");
        Assert.state(timeZone != null && !timeZone.isBlank(), "올바른 ERP_TIME_ZONE이 필요합니다.");
        this.mailAddress = mailAddress;
        this.timeZone = ZoneId.of(timeZone);
    }

    String mailAddress() {
        return mailAddress;
    }

    ZoneId timeZone() {
        return timeZone;
    }
}
