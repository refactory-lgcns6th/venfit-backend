package com.venfit.backend.rfq;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** 독촉 초안을 만드는 주기. 기본은 꺼져 있다. 켜자마자 한 번 돌아 놓친 실행을 채운다. */
@Configuration
@EnableScheduling
@ConditionalOnProperty("venfit.mail.reminder-enabled")
class ReminderPolling {

    private final Reminders reminders;

    ReminderPolling(Reminders reminders) {
        this.reminders = reminders;
    }

    @Scheduled(fixedDelayString = "${venfit.mail.reminder-interval:PT1H}")
    void poll() {
        reminders.run(Clock.systemUTC());
    }
}
