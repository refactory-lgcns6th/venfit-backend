package com.venfit.crawler;

import com.venfit.crawler.ReadFailure.Reason;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** 시스템 DNS와 HTML 파서는 인터럽트에 멈추지 않아 프로세스째 종료한다. */
@Component
class PageReadProcess {

    static final String READ_PAGE = "--read-page";
    private static final Logger log = LoggerFactory.getLogger(PageReadProcess.class);
    private static final JsonMapper json = new JsonMapper();

    record Result(PageReader.Page page, Reason failure) {}

    PageReader.Page read(String url) {
        String host = "-";
        String result = "OK";
        try {
            URI at = PageReader.allowed(URI.create(""), url);
            host = at.getHost();
            Result read = execute(command(), at.toString(), Duration.ofSeconds(20));
            if (read.failure() != null) {
                throw new ReadFailure(read.failure());
            }
            host = URI.create(read.page().url()).getHost();
            return read.page();
        } catch (ReadFailure e) {
            result = e.reason.name();
            throw e;
        } finally {
            log.info("웹 페이지 읽기: host={}, result={}", host, result);
        }
    }

    private static List<String> command() {
        var command =
                new ArrayList<>(
                        List.of(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "-Xmx96m",
                                "-XX:+UseSerialGC",
                                "-XX:TieredStopAtLevel=1"));
        String classpath = System.getProperty("java.class.path");
        if (CrawlerApplication.class
                .getResource("CrawlerApplication.class")
                .getProtocol()
                .equals("jar")) {
            command.addAll(List.of("-jar", classpath));
        } else {
            command.addAll(List.of("-cp", classpath, CrawlerApplication.class.getName()));
        }
        command.add(READ_PAGE);
        return command;
    }

    static Result execute(List<String> command, String url, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        try {
            Path exchange = Files.createTempFile("crawler-", ".tmp");
            try {
                Files.writeString(exchange, url);
                var args = new ArrayList<>(command);
                args.add(exchange.toString());
                Process process =
                        new ProcessBuilder(args)
                                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                                .redirectError(ProcessBuilder.Redirect.DISCARD)
                                .start();
                try {
                    if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                        throw new ReadFailure(Reason.TIMEOUT);
                    }
                    if (process.exitValue() != 0) {
                        throw new ReadFailure(Reason.CONNECTION_FAILED);
                    }
                    return json.readValue(exchange, Result.class);
                } finally {
                    if (process.isAlive()) {
                        process.destroyForcibly().onExit().join();
                    }
                }
            } finally {
                Files.deleteIfExists(exchange);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ReadFailure(Reason.TIMEOUT);
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw new ReadFailure(Reason.CONNECTION_FAILED);
        }
    }

    static void run(Path exchange) throws IOException {
        String url = Files.readString(exchange);
        Result result;
        try (var reader = new PageReader()) {
            result = new Result(reader.read(url), null);
        } catch (ReadFailure e) {
            result = new Result(null, e.reason);
        }
        json.writeValue(exchange, result);
    }
}
