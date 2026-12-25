package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ReplyPollingTests {

	private final ReplyCollector collector = mock();
	private final ApplicationContextRunner context = new ApplicationContextRunner().withBean(ReplyCollector.class, () -> collector)
		.withUserConfiguration(ReplyPolling.class);

	@Test
	void runsOnlyWhenEnabled() {
		context.run(c -> assertThat(c).doesNotHaveBean(ReplyPolling.class));
		context.withPropertyValues("venfit.mail.poll-enabled=true").run(c -> verify(collector, timeout(5000)).collect());
	}

}
