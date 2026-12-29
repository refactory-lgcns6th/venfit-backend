package com.venfit.backend;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 업무 기록·실행 기록·작업 실행 기록과 로그에 남기면 안 되는 값과 그 검사. 각 업무의 시험이 함께 쓴다. */
public class ExposureTests {

    public static final int UNIT_PRICE = 367459133;
    public static final int AMOUNT = 734918266;
    public static final String MAIL_BODY = "SECRET-MAIL-BODY 단가 367,459,133원";

    /** ERP가 받은 값을 거절 사유에 되돌려 주는 상황. */
    public static final String ERP_TEXT =
            "token-P20101-write 367,459,133 734918266.00 " + MAIL_BODY;

    /** 토큰은 모두 token-으로 시작한다. */
    private static final Pattern SECRET =
            Pattern.compile("token-|SECRET-MAIL-BODY|" + digits(UNIT_PRICE) + "|" + digits(AMOUNT));

    /** 1,234,567과 1.234567E6도 찾는다. */
    private static String digits(int value) {
        return String.join("[,. _]?", String.valueOf(value).split(""));
    }

    /**
     * 열을 고르지 않고 행 전체를 본다. 나중에 늘어난 열도 검사된다.
     *
     * @param filled 이 업무가 행을 남기는 표. 비어 있으면 검사가 헛돈 것이라 실패한다.
     */
    public static void assertNotRecorded(JdbcClient jdbc, CapturedOutput output, String... filled) {
        for (String table : List.of("work_record", "execution", "task_run")) {
            var rows =
                    jdbc.sql("SELECT r::text FROM venfit." + table + " r")
                            .query(String.class)
                            .list();
            if (List.of(filled).contains(table)) {
                assertThat(rows).as(table).isNotEmpty();
            }
            assertThat(String.join("\n", rows)).as(table).doesNotContainPattern(SECRET);
        }
        // 로그를 잡지 못한 채 통과하지 않게 한 줄을 찍어 확인한다.
        LoggerFactory.getLogger(ExposureTests.class).info("exposure-check");
        assertThat(output.getAll())
                .as("로그")
                .contains("exposure-check")
                .doesNotContainPattern(SECRET);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "367459133",
                "367,459,133",
                "367459133.00",
                "3.67459133E8",
                "734918266",
                "token-P20101-write",
                MAIL_BODY
            })
    void findsEveryNotation(String text) {
        assertThat("앞 " + text + " 뒤").containsPattern(SECRET);
    }
}
