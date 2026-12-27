package com.venfit.sync;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** 한 번 돌고 끝나는 작업. 성공하면 0, 실패하면 1로 끝난다. */
@SpringBootApplication
@ConfigurationPropertiesScan
public class SyncApplication {

    public static void main(String[] args) {
        if (args.length > 0) {
            // 같은 이미지를 쓰는 graph-sync 작업이 업체 표 동기화를 돌리지 않게 막는다
            System.err.println("아직 없는 작업: " + args[0]);
            System.exit(2);
        }
        var context = SpringApplication.run(SyncApplication.class, args);
        boolean ok = context.getBean(MirrorSync.class).run();
        System.exit(SpringApplication.exit(context, () -> ok ? 0 : 1));
    }
}
