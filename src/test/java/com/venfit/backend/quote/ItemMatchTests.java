package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ItemMatchTests {

	private static final Object SPECS = List.of(Map.of("name", "규격", "value", "알루미나 세라믹, φ6 x 120mm, CVD 서셉터용"));

	@ParameterizedTest
	@CsvSource(delimiter = '|', textBlock = """
			볼트 M6 (20개입)        | true
			육각 볼트M6            | true
			볼트 M60              | false
			볼트 M6.5             | false
			볼트 M16              | false
			너트 M6               | false
			SCR-1001 체결 부품     | true
			SCR-10012 체결 부품    | false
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
	@CsvSource(delimiter = '|', textBlock = """
			글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)      | true
			글라스 리프트 핀 알루미나세라믹 Ø 6×120 mm          | true
			글라스 리프트 핀 (알루미나 세라믹, φ6mm x 120mm)    | false
			글라스 리프트 핀 (알루미나 세라믹, φ9 x 120mm)      | false
			글라스 리프트 핀 (알루미나 세라믹, φ6 x 1,200mm)    | false
			글라스 리프트 핀 (스테인리스, φ6 x 120mm)          | false
			글라스 리프트 핀                                 | false
			""")
	void specsMustBeWrittenInTheQuote(String raw, boolean expected) {
		assertThat(ItemMatch.specified(raw, SPECS)).isEqualTo(expected);
	}

	@Test
	void readsTheShapesSpecsAreStoredIn() {
		assertThat(ItemMatch.specified("핀", null)).isTrue();
		assertThat(ItemMatch.specified("핀", List.of())).isTrue();
		assertThat(ItemMatch.specified("핀 길이 120mm", List.of(Map.of("axis", "길이", "value", 120, "unit", "mm")))).isTrue();
		assertThat(ItemMatch.specified("핀 길이 90mm", List.of(Map.of("axis", "길이", "value", 120, "unit", "mm")))).isFalse();
	}

}
