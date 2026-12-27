package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.support.SimpleTriggerContext;

class ReplyPollingTests {

    private final ReplyCollector collector = mock();
    private final ApplicationContextRunner context =
            new ApplicationContextRunner()
                    .withBean(ReplyCollector.class, () -> collector)
                    .withUserConfiguration(ReplyPolling.class);

    @Test
    void runsOnlyWhenEnabled() {
        context.run(c -> assertThat(c).doesNotHaveBean(ReplyPolling.class));
        context.withPropertyValues(
                        "venfit.mail.poll-enabled=true", "venfit.mail.poll-cron=* * * * * *")
                .run(c -> verify(collector, timeout(5000)).collect());
    }

    /** 노드와 DB가 꺼지는 밤과 주말에는 돌지 않는다. */
    @Test
    void runsOnWeekdaysFromNineToEighteenInKorea() {
        context.withPropertyValues("venfit.mail.poll-enabled=true")
                .run(c -> {
                    var task =
                            (CronTask)
                                    c.getBean(ScheduledAnnotationBeanPostProcessor.class)
                                            .getScheduledTasks()
                                            .iterator()
                                            .next()
                                            .getTask();
                    assertThat(next(task, "2026-12-24T17:50:00+09:00"))
                            .isEqualTo("2026-12-24T17:55+09:00");
                    assertThat(next(task, "2026-12-24T17:55:00+09:00"))
                            .isEqualTo("2026-12-25T09:00+09:00");
                    assertThat(next(task, "2026-12-25T18:00:00+09:00"))
                            .isEqualTo("2026-12-28T09:00+09:00");
                });
    }

    private static String next(CronTask task, String from) {
        var now = OffsetDateTime.parse(from);
        var context = new SimpleTriggerContext(Clock.fixed(now.toInstant(), ZoneOffset.UTC));
        return task.getTrigger().nextExecution(context).atOffset(now.getOffset()).toString();
    }
}
