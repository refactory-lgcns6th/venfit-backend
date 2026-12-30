package com.venfit.crawler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class PageReadProcessTests {

    private static final String JAVA =
            Path.of(System.getProperty("java.home"), "bin", "java").toString();

    @TempDir Path dir;

    @Test
    void runsTheReaderFromTheBootJar() {
        var command = List.of(JAVA, "-jar", "build/libs/app.jar", PageReadProcess.READ_PAGE);
        var result = PageReadProcess.execute(command, "http://127.0.0.1/", Duration.ofSeconds(10));
        assertThat(result.failure()).isEqualTo(ReadFailure.Reason.ADDRESS_BLOCKED);
    }

    @Test
    @Timeout(12)
    void killsAReaderStuckInDns() throws IOException {
        Path pidFile = dir.resolve("pid");
        var command =
                List.of(
                        JAVA,
                        "-cp",
                        System.getProperty("crawler.test.classpath"),
                        StalledDns.class.getName(),
                        pidFile.toString());
        ReadFailure failure =
                catchThrowableOfType(
                        ReadFailure.class,
                        () ->
                                PageReadProcess.execute(
                                        command, "http://shop.example/", Duration.ofSeconds(4)));
        assertThat(failure.reason).isEqualTo(ReadFailure.Reason.TIMEOUT);
        assertThat(ProcessHandle.of(Long.parseLong(Files.readString(pidFile)))).isEmpty();
    }

    public static class StalledDns {

        public static void main(String[] args) throws IOException {
            var dns =
                    new DnsResolver() {
                        @Override
                        public InetAddress[] resolve(String host) {
                            try {
                                Files.writeString(
                                        Path.of(args[0]),
                                        Long.toString(ProcessHandle.current().pid()));
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                            while (true) {
                                LockSupport.park();
                                Thread.interrupted();
                            }
                        }

                        @Override
                        public String resolveCanonicalHostname(String host) {
                            return host;
                        }
                    };
            try (var reader =
                    new PageReader(dns, PoolingHttpClientConnectionManagerBuilder.create())) {
                reader.read(Files.readString(Path.of(args[1])));
            }
        }
    }
}
