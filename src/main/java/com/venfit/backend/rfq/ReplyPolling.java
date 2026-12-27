package com.venfit.backend.rfq;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** 회신 수집 주기(E-04). 기본은 꺼져 있고, 켜면 평일 09~18시(한국 시각)에만 돈다. */
@Configuration
@EnableScheduling
@ConditionalOnProperty("venfit.mail.poll-enabled")
class ReplyPolling {

    private final ReplyCollector collector;

    ReplyPolling(ReplyCollector collector) {
        this.collector = collector;
    }

    @Scheduled(cron = "${venfit.mail.poll-cron:0 */5 9-17 * * MON-FRI}", zone = "Asia/Seoul")
    void poll() {
        collector.collect();
    }
}
