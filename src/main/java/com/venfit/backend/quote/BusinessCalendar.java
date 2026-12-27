package com.venfit.backend.quote;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** app_config의 business_calendar/연도. 값은 주말 외 휴일 목록 [{"date": "2027-01-01", "name": "신정"}]이다. */
record BusinessCalendar(Map<Integer, Year> years) {

    static final String PREFIX = "business_calendar/";

    record Year(int version, Set<LocalDate> holidays) {}

    /** 도착일과 계산에 쓴 달력의 키·버전. */
    record Arrival(LocalDate date, String calendarKey) {}

    /** value는 읽은 JSON이다. 형식이 다르면 틀린 날짜를 내지 않게 그 해의 달력이 없는 것으로 본다. */
    static BusinessCalendar of(List<Entry> entries) {
        Map<Integer, Year> years = new HashMap<>();
        for (Entry entry : entries) {
            try {
                int year = Integer.parseInt(entry.key().substring(PREFIX.length()));
                Set<LocalDate> holidays = new HashSet<>();
                for (Object item : (List<?>) entry.value()) {
                    LocalDate date = LocalDate.parse((String) ((Map<?, ?>) item).get("date"));
                    if (date.getYear() != year) {
                        throw new IllegalArgumentException("다른 해의 날짜");
                    }
                    holidays.add(date);
                }
                years.put(year, new Year(entry.version(), holidays));
            } catch (RuntimeException ignored) {
            }
        }
        return new BusinessCalendar(years);
    }

    record Entry(String key, Object value, int version) {}

    /** 발주일 다음 날부터 영업일만 센다. 필요한 해의 달력이 없으면 null이다. */
    Arrival arrive(LocalDate orderDate, int days) {
        if (days <= 0) {
            return new Arrival(orderDate, "");
        }
        LocalDate date = orderDate;
        for (int left = days; left > 0; ) {
            date = date.plusDays(1);
            Year year = years.get(date.getYear());
            if (year == null) {
                return null;
            }
            if (date.getDayOfWeek() != DayOfWeek.SATURDAY
                    && date.getDayOfWeek() != DayOfWeek.SUNDAY
                    && !year.holidays().contains(date)) {
                left--;
            }
        }
        return new Arrival(
                date,
                IntStream.rangeClosed(orderDate.plusDays(1).getYear(), date.getYear())
                        .mapToObj(y -> PREFIX + y + ":v" + years.get(y).version())
                        .collect(Collectors.joining(",")));
    }
}
