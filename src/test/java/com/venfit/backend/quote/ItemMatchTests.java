package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ItemMatchTests {

    private static final Object SPECS =
            List.of(Map.of("name", "규격", "value", "알루미나 세라믹, φ6 x 120mm, CVD 서셉터용"));

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            textBlock =
                    """
                    볼트 M6 (20개입)        | true
                    육각 볼트M6            | true
                    육각볼트 M6           | false
                    볼트 M60              | false
                    볼트 M6.5             | false
                    볼트 M16              | false
                    너트 M6               | false
                    SCR-1001 체결 부품     | true
                    SCR-10012 체결 부품    | false
                    SCR-1001-B 체결 부품   | false
                    """)
    void namesDoNotMatchInsideALongerNumber(String raw, boolean expected) {
        assertThat(ItemMatch.named(raw, "볼트 M6", "SCR-1001", false)).isEqualTo(expected);
    }

    @Test
    void extractorCannotOverrideADifferentSize() {
        assertThat(ItemMatch.named("육각볼트 M60", "볼트 M6", null, true)).isFalse();
        assertThat(ItemMatch.named("리프트핀 유리용 글라스", "글라스 리프트 핀", null, true)).isTrue();
        assertThat(ItemMatch.named("리프트핀 유리용 글라스", "글라스 리프트 핀", null, false)).isFalse();
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            textBlock =
                    """
                    글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)            | true
                    글라스 리프트 핀 알루미나세라믹 Ø 6×120 mm                | true
                    글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm, CVD 서셉터용) | true
                    글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm, 식각용)      | false
                    글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm, 식각 전용) | false
                    글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm, 식각장비전용) | false
                    글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm, 에칭 겸용) | false
                    글라스 리프트 핀 (알루미나 세라믹, φ9 x 120mm)            | false
                    글라스 리프트 핀 (알루미나 세라믹, φ6 x 1,200mm)          | false
                    글라스 리프트 핀 (스테인리스, φ6 x 120mm)                | false
                    글라스 리프트 핀                                       | false
                    """)
    void specsMustBeWrittenInTheQuote(String raw, boolean expected) {
        assertThat(ItemMatch.specified(raw, SPECS)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            textBlock =
                    """
                    스테인리스, 무광 | 볼트 알루미늄 무광      | false
                    철            | 볼트 알루미늄          | false
                    철            | 볼트 철              | true
                    스틸           | 볼트 스테인리스스틸      | false
                    50x50x6       | 앵글 50x6x6          | false
                    50x50x6       | 앵글 50 × 50 × 6     | true
                    30x50         | 앵글 50x30           | false
                    30x50         | 앵글 30x50x10        | false
                    -20℃          | 씰 20 ℃             | false
                    20℃           | 씰 -20℃             | false
                    -20℃          | 씰 (−20 ℃)          | true
                    SUS304        | 볼트 SUS304L         | false
                    φ6, 20mm      | 핀 φ62, 0mm          | false
                    알루미나 세라믹 φ6 x 120mm CVD 서셉터용 | 핀 스테인리스 φ9 x 200mm | false
                    최대 사용 압력 10bar | 밸브 5bar        | false
                    SUS304 사용    | 볼트 알루미늄          | false
                    M6 볼트용      | 와셔 M8              | false
                    """)
    void differentSpecsAreNotAccepted(String wanted, String raw, boolean expected) {
        assertThat(ItemMatch.specified(raw, List.of(Map.of("name", "규격", "value", wanted))))
                .isEqualTo(expected);
    }

    /** T-03의 규격 모양. category와 specName은 견적서에 없을 수 있어 보지 않는다. */
    @Test
    void readsTheShapeOfTheContract() {
        var length =
                new HashMap<String, Object>(Map.of("specName", "길이", "unit", "mm", "value", 20));
        var material =
                new HashMap<String, Object>(Map.of("specName", "재질", "categorical", "스테인리스"));
        material.put("unit", null);
        material.put("value", null);
        var specs = Map.of("category", List.of("체결", "볼트"), "specList", List.of(length, material));
        assertThat(ItemMatch.specified("볼트 스테인리스 20mm", specs)).isTrue();
        assertThat(ItemMatch.specified("볼트 재질 알루미늄 길이 20mm", specs)).isFalse();
        assertThat(ItemMatch.specified("볼트 스테인리스 25mm", specs)).isFalse();
    }

    /** 숫자 축이 여럿이면 값이 어느 축의 것인지까지 맞아야 한다. */
    @Test
    void valuesOfOtherAxesAreNotReused() {
        var plate =
                List.of(
                        Map.of("specName", "두께", "unit", "mm", "value", 2),
                        Map.of("specName", "폭", "unit", "mm", "value", "2"));
        assertThat(ItemMatch.specified("판 두께 2mm 폭 2 mm", plate)).isTrue();
        assertThat(ItemMatch.specified("판 두께 2mm 폭 30mm", plate)).isFalse();
        var ring =
                List.of(
                        Map.of("specName", "내경", "unit", "mm", "value", 10),
                        Map.of("specName", "외경", "unit", "mm", "value", 20));
        assertThat(ItemMatch.specified("링 내경 20mm 외경 10mm", ring)).isFalse();
        assertThat(ItemMatch.specified("모터 2극 4대", List.of(Map.of("specName", "극수", "value", 4))))
                .isFalse();
        assertThat(
                        ItemMatch.specified(
                                "필터 농도 2개",
                                List.of(Map.of("specName", "농도", "unit", "%", "value", 2))))
                .isFalse();
    }

    @Test
    void valuesThatCannotBeReadGoToTheBuyer() {
        assertThat(ItemMatch.specified("핀", null)).isTrue();
        assertThat(ItemMatch.specified("핀", List.of())).isTrue();
        assertThat(
                        ItemMatch.specified(
                                "핀", Map.of("category", List.of("핀"), "specList", List.of())))
                .isTrue();
        assertThat(ItemMatch.specified("방폭 모터", List.of(Map.of("specName", "방폭", "value", true))))
                .isFalse();
        assertThat(ItemMatch.specified("모터", List.of(Map.of("specName", "전압", "unit", "V"))))
                .isFalse();
    }
}
