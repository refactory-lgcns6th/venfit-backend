package com.venfit.crawler;

import java.io.IOException;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class CrawlerApplication {

    public static void main(String[] args) throws IOException {
        if (args.length == 2 && args[0].equals(PageReadProcess.READ_PAGE)) {
            PageReadProcess.run(Path.of(args[1]));
            return;
        }
        SpringApplication.run(CrawlerApplication.class, args);
    }
}
