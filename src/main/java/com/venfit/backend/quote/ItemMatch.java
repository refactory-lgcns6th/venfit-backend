package com.venfit.backend.quote;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** 견적의 품목 원문과 요청 품목·규격의 대조. 확실하지 않으면 다르다고 보고 담당자가 확인한다(U-127). */
final class ItemMatch {

	/** "φ6×120mm", "-20", "mat-100110"처럼 이어 쓴 값은 한 낱말로 본다. */
	private static final Pattern TOKEN = Pattern.compile("(?:(?<![\\p{L}\\p{N}])-(?=\\p{N}))?[\\p{L}\\p{N}]+(?:[-.×][\\p{L}\\p{N}]+)*");

	private ItemMatch() {
	}

	/** 품목명이나 품목코드가 원문에 있는지. */
	static boolean named(String raw, String itemName, String erpItemCode, boolean extractorMatched) {
		List<String> source = tokens(raw);
		if (written(source, itemName) || written(source, erpItemCode)) {
			return true;
		}
		// 표기가 조금 다른 품목명은 추출기가 같다고 하고 품목명 낱말의 절반 이상이 원문에 있을 때만 같은 품목으로 본다. 숫자가 든 낱말은 모두 있어야 한다.
		if (!extractorMatched || itemName == null || itemName.isBlank()) {
			return false;
		}
		List<String> words = tokens(itemName);
		String joined = String.join("", source);
		return source.containsAll(words.stream().filter(ItemMatch::numeric).toList()) && words.stream().filter(joined::contains).count() * 2 >= words.size();
	}

	/** 요청 규격이 원문에 모두 있는지. 요청에 규격이 없으면 볼 것이 없다. */
	static boolean specified(String raw, Object specs) {
		List<String> wanted = new ArrayList<>();
		if (!collect(specs, wanted)) {
			return false;
		}
		List<String> source = tokens(raw);
		return wanted.stream().flatMap(v -> Stream.of(normalize(v).split("[,;\\n]"))).filter(v -> !tokens(v).isEmpty())
			.allMatch(v -> written(source, v) || purpose(tokens(v)) && !purpose(source));
	}

	/** "CVD 서셉터용"처럼 쓰는 곳을 적은 값은 견적서에 없을 수 있다. 견적서가 다른 용도를 적었으면 담당자가 본다. */
	private static boolean purpose(List<String> tokens) {
		return tokens.stream().anyMatch(t -> t.length() > 1 && t.endsWith("용"));
	}

	/** 띄어쓰기만 다른 것은 같게 보되, M6이 M60에 들어 있는 것처럼 낱말의 일부만 같은 것은 다르다. */
	private static boolean written(List<String> source, String wanted) {
		String target = join(wanted == null ? List.of() : tokens(wanted));
		for (int from = 0; from < source.size() && !target.isEmpty(); from++) {
			for (int to = from + 1; to <= source.size(); to++) {
				if (join(source.subList(from, to)).equals(target)) {
					return true;
				}
			}
		}
		return false;
	}

	/** 숫자끼리는 붙여서 다른 수가 되지 않게 나눈다. */
	private static String join(List<String> tokens) {
		StringBuilder joined = new StringBuilder();
		String before = "";
		for (String token : tokens) {
			joined.append(numeric(before) && numeric(token) ? "|" : "").append(token);
			before = token;
		}
		return joined.toString();
	}

	private static boolean numeric(String token) {
		return token.chars().anyMatch(Character::isDigit);
	}

	private static List<String> tokens(String text) {
		return TOKEN.matcher(normalize(text)).results().map(MatchResult::group).toList();
	}

	/** "Ø6 x 120 mm"와 "φ6×120mm"처럼 적는 법만 다른 것을 맞춘다. */
	private static String normalize(String text) {
		return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
			.replaceAll("[ø∅⌀]", "φ")
			.replace('−', '-')
			.replaceAll("(?<=\\d),(?=\\d{3}(?!\\d))", "")
			.replaceAll("φ\\s+(?=\\d)", "φ")
			.replaceAll("\\s*°\\s*", "")
			.replaceAll("(?<=\\d)\\s+(?=(?:mm|cm|m|μm|kg|g|v|w|c)(?![\\p{L}\\p{N}]))", "")
			.replaceAll("(?<=\\d|mm|cm)\\s*[x×*]\\s*(?=[φ\\d])", "×")
			.replaceAll("(?<=\\p{IsHangul})(?=[a-zφ\\d])|(?<=[a-zφ\\d])(?=\\p{IsHangul})", " ");
	}

	/** specs에서 견적서에 적혀 있어야 할 값을 모은다. 글자로 대조할 수 없는 모양이면 false다. */
	private static boolean collect(Object specs, List<String> wanted) {
		if (specs == null) {
			return true;
		}
		if (specs instanceof List<?> list) {
			return list.stream().allMatch(item -> collect(item, wanted));
		}
		if (!(specs instanceof Map<?, ?> map) || map.isEmpty()) {
			return specs instanceof Map<?, ?>;
		}
		if (map.containsKey("specList")) {
			return collect(map.get("specList"), wanted);
		}
		List<?> values = Stream.of("value", "minValue", "maxValue", "categorical").map(k -> (Object) map.get(k)).filter(v -> v != null).toList();
		if (values.isEmpty() || !values.stream().allMatch(v -> v instanceof Number || v instanceof String s && !s.isBlank())) {
			return false;
		}
		Object unit = map.get("unit");
		values.forEach(v -> wanted.add(v instanceof Number && unit != null ? v + " " + unit : v.toString()));
		return true;
	}

}
