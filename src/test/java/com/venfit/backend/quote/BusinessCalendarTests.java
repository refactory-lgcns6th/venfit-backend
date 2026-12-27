package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.quote.BusinessCalendar.Arrival;
import com.venfit.backend.quote.BusinessCalendar.Entry;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BusinessCalendarTests {

    private static final Entry Y2026 =
            new Entry(
                    "business_calendar/2026",
                    List.of(Map.of("date", "2026-12-25", "name", "성탄절")),
                    1);
    private static final Entry Y2027 =
            new Entry(
                    "business_calendar/2027",
                    List.of(Map.of("date", "2027-01-01", "name", "신정")),
                    3);

    @Test
    void skipsWeekendsAndHolidaysAcrossYears() {
        var calendar = BusinessCalendar.of(List.of(Y2026, Y2027));
        // 12/24(목) 다음 영업일: 28·29·30·31, 1/4
        assertThat(calendar.arrive(LocalDate.of(2026, 12, 24), 5))
                .isEqualTo(
                        new Arrival(
                                LocalDate.of(2027, 1, 4),
                                "business_calendar/2026:v1,business_calendar/2027:v3"));
        assertThat(calendar.arrive(LocalDate.of(2026, 12, 24), 1))
                .isEqualTo(new Arrival(LocalDate.of(2026, 12, 28), "business_calendar/2026:v1"));
        assertThat(calendar.arrive(LocalDate.of(2026, 12, 24), 0).date())
                .isEqualTo(LocalDate.of(2026, 12, 24));
    }

    @Test
    void givesNoDateWithoutAReadableCalendar() {
        LocalDate order = LocalDate.of(2026, 12, 24);
        assertThat(BusinessCalendar.of(List.of(Y2026)).arrive(order, 5)).isNull();
        for (Object broken :
                List.of(
                        "2027-01-01",
                        List.of("2027-01-01"),
                        List.of(Map.of("date", "1/1")),
                        List.of(Map.of("date", "2028-01-01")))) {
            assertThat(
                            BusinessCalendar.of(
                                            List.of(
                                                    Y2026,
                                                    new Entry("business_calendar/2027", broken, 1)))
                                    .arrive(order, 5))
                    .isNull();
        }
    }
}
