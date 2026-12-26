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
    private static final Pattern TOKEN =
            Pattern.compile(
                    "(?:(?<![\\p{L}\\p{N}])-(?=\\p{N}))?[\\p{L}\\p{N}]+(?:[-.×][\\p{L}\\p{N}]+)*");

    private ItemMatch() {}

    /** 품목명이나 품목코드가 원문에 있는지. */
    static boolean named(
            String raw, String itemName, String erpItemCode, boolean extractorMatched) {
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
        return source.containsAll(words.stream().filter(ItemMatch::numeric).toList())
                && words.stream().filter(joined::contains).count() * 2 >= words.size();
    }

    /** 요청 규격이 원문에 모두 있는지. 요청에 규격이 없으면 볼 것이 없다. */
    static boolean specified(String raw, Object specs) {
        List<String> wanted = new ArrayList<>();
        if (!collect(specs, wanted)) {
            return false;
        }
        List<String> source = tokens(raw);
        return wanted.stream()
                .flatMap(v -> Stream.of(normalize(v).split("[,;\\n]")))
                .filter(v -> !tokens(v).isEmpty())
                .allMatch(v ->
                        written(source, v)
                                || purposeOnly(tokens(v))
                                        && source.stream().noneMatch(ItemMatch::usage));
    }

    /** "CVD 서셉터용"처럼 쓰는 곳만 적은 값은 견적서에 없을 수 있다. 치수나 재질이 섞였을 수 있는 긴 값은 빼지 않는다. */
    private static boolean purposeOnly(List<String> tokens) {
        return tokens.size() <= 2
                && tokens.stream().noneMatch(ItemMatch::numeric)
                && usage(tokens.getLast())
                && !tokens.getLast().matches(".*(사용|적용|허용|겸용|전용|범용|내용|비용)");
    }

    /** 견적의 "식각 전용"도 다른 용도를 적은 것이므로 "용"으로 끝나면 모두 센다. */
    private static boolean usage(String token) {
        return token.length() > 1 && token.endsWith("용");
    }

    // shortcut: "스테인리스 스틸"의 스틸처럼 더 긴 표기의 한 낱말은 가리지 못한다, 품목 표현 사전과 이어지면 그것으로 비교한다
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
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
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
        if (specs instanceof Map<?, ?> map && map.containsKey("specList")) {
            return collect(map.get("specList"), wanted);
        }
        if (specs == null || specs instanceof Map<?, ?> map && map.isEmpty()) {
            return true;
        }
        if (!(specs instanceof List<?> list)) {
            return false;
        }
        // 숫자 축이 여럿이면 두께 2mm를 폭 2mm로 읽지 않게 축 이름까지 본다.
        boolean several =
                list.stream()
                                .filter(item ->
                                        item instanceof Map<?, ?> axis
                                                && values(axis).stream()
                                                        .anyMatch(ItemMatch::number))
                                .count()
                        > 1;
        return list.stream()
                .allMatch(item ->
                        item instanceof Map<?, ?> axis && collectAxis(axis, several, wanted));
    }

    private static boolean collectAxis(Map<?, ?> axis, boolean several, List<String> wanted) {
        List<String> values = values(axis);
        String unit = axis.get("unit") == null ? "" : axis.get("unit").toString();
        Object name =
                Stream.of("specName", "name", "axis")
                        .map(k -> (Object) axis.get(k))
                        .filter(v -> v != null)
                        .findFirst()
                        .orElse(null);
        for (String value : values) {
            // 단위가 없거나 %처럼 낱말로 남지 않는 단위면 무엇의 수인지 알 수 없다.
            if (tokens(value).isEmpty()
                    || number(value) && (tokens(unit).isEmpty() || several && name == null)) {
                return false;
            }
            wanted.add(!number(value) ? value : (several ? name + " " : "") + value + " " + unit);
        }
        return !values.isEmpty();
    }

    /** 참·거짓처럼 글자로 대조할 수 없는 값은 빈 글자로 둔다. */
    private static List<String> values(Map<?, ?> axis) {
        return Stream.of("value", "minValue", "maxValue", "categorical")
                .map(k -> (Object) axis.get(k))
                .filter(v -> v != null)
                .map(v -> v instanceof Number || v instanceof String ? v.toString() : "")
                .toList();
    }

    private static boolean number(String value) {
        return value.strip().matches("-?\\d+(\\.\\d+)?");
    }
}
