package com.venfit.backend.rfq;


import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** 회신 수집 주기. 기본은 꺼져 있다. */
@Configuration
@EnableScheduling
@ConditionalOnProperty("venfit.mail.poll-enabled")
class ReplyPolling {

	private final ReplyCollector collector;

	ReplyPolling(ReplyCollector collector) {
		this.collector = collector;
	}

	@Scheduled(fixedDelayString = "${venfit.mail.poll-interval:PT5M}")
	void poll() {
		collector.collect();
	}

}
