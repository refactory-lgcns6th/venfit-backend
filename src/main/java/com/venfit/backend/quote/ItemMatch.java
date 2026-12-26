package com.venfit.backend.quote;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 견적의 품목 원문과 요청 품목·규격의 대조. 확실하지 않으면 다르다고 보고 담당자가 확인한다(U-127). */
final class ItemMatch {

	private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}]+(?:\\.\\p{N}+)*");

	private ItemMatch() {
	}

	/** 품목명이나 품목코드가 원문에 있는지. M6이 M60에 들어 있는 것처럼 숫자가 이어지는 것은 다른 품목이다. */
	static boolean named(String raw, String itemName, String erpItemCode, boolean extractorMatched) {
		if (contains(raw, itemName) || contains(raw, erpItemCode)) {
			return true;
		}
		// 표기가 조금 다른 품목명은 추출기가 같다고 하고 품목명 단어의 절반 이상이 원문에 있을 때만 같은 품목으로 본다.
		return extractorMatched && itemName != null && !itemName.isBlank() && hasNumbers(raw, itemName)
				&& hasHalf(raw, List.of(itemName.trim().split("\\s+")));
	}

	/** 요청 규격이 원문에 있는지. 치수·모델처럼 숫자가 든 값은 모두, 재질·용도 같은 낱말은 절반 이상 있어야 한다. 요청에 규격이 없으면 볼 것이 없다. */
	// shortcut: 낱말이 절반 이상 같으면 재질이 달라도 지나갈 수 있다, 규격이 축별로 들어오면 축마다 비교한다
	static boolean specified(String raw, Object specs) {
		String wanted = text(specs);
		return hasNumbers(raw, wanted) && hasHalf(raw, tokens(wanted).stream().filter(t -> !numeric(t) && t.length() > 1).toList());
	}

	private static boolean contains(String raw, String wanted) {
		return wanted != null && !wanted.isBlank() && compact(raw).contains(compact(wanted)) && hasNumbers(raw, wanted);
	}

	private static boolean hasNumbers(String raw, String wanted) {
		return new HashSet<>(tokens(raw)).containsAll(tokens(wanted).stream().filter(ItemMatch::numeric).toList());
	}

	private static boolean hasHalf(String raw, List<String> words) {
		String compact = compact(raw);
		return words.stream().filter(w -> compact.contains(compact(w))).count() * 2 >= words.size();
	}

	private static boolean numeric(String token) {
		return token.chars().anyMatch(Character::isDigit);
	}

	private static List<String> tokens(String text) {
		return TOKEN.matcher(normalize(text)).results().map(MatchResult::group).toList();
	}

	private static String compact(String text) {
		return normalize(text).replaceAll("\\s+", "");
	}

	/** "Ø6 × 120 mm"와 "φ6x120mm"처럼 적는 법만 다른 것을 맞춘다. */
	private static String normalize(String text) {
		return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
			.replaceAll("[ø∅⌀]", "φ")
			.replaceAll("(?<=\\d),(?=\\d{3})", "")
			.replaceAll("φ\\s+(?=\\d)", "φ")
			.replaceAll("(?<=\\d)\\s+(?=(?:mm|cm|m|μm|kg|g|v|w)(?![\\p{L}\\p{N}]))", "")
			.replaceAll("(?<=\\d|mm|cm)\\s*[x×*]\\s*(?=[φ\\d])", " ")
			.replaceAll("(?<=\\p{IsHangul})(?=[a-zφ\\d])|(?<=[a-zφ\\d])(?=\\p{IsHangul})", " ");
	}

	/** specs의 값만 이어 붙인다. 축 이름은 견적서에 없을 수 있어 뺀다. */
	private static String text(Object specs) {
		if (specs instanceof List<?> list) {
			return list.stream().map(ItemMatch::text).collect(Collectors.joining(" "));
		}
		if (specs instanceof Map<?, ?> map) {
			return map.containsKey("value") ? text(map.get("value")) + text(map.get("unit")) : text(List.copyOf(map.values()));
		}
		return specs instanceof String || specs instanceof Number ? specs.toString() : "";
	}

}
