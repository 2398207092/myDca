package com.fundtracker.service;

import com.fundtracker.model.entity.HolidayCalendar;
import com.fundtracker.repository.HolidayCalendarRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * 交易日历测试（2026-12-06）。
 * 重点守 QDII 规则：中国开市 且 美国开市，缺一不可。
 */
@ExtendWith(MockitoExtension.class)
class TradingCalendarTest {

    @Mock private HolidayCalendarRepository repository;

    private TradingCalendar calendar;

    @BeforeEach
    void setUp() {
        LocalDate[] chinaHolidays = {
                LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 2),
                LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 6),
                LocalDate.of(2026, 10, 7),
        };
        List<HolidayCalendar> rows = new java.util.ArrayList<>();
        for (LocalDate d : chinaHolidays) {
            rows.add(HolidayCalendar.builder().id("c-" + d).market("china").holidayDate(d).build());
        }
        rows.add(HolidayCalendar.builder().id("u-1").market("us")
                .holidayDate(LocalDate.of(2026, 11, 26)).build());

        when(repository.findAll()).thenReturn(rows);
        calendar = new TradingCalendar(repository);
        calendar.init();
    }

    @Test
    @DisplayName("美国假日、中国开市 → QDII 不可投（11-26 感恩节）")
    void usHolidayBlocksQdii() {
        LocalDate d = LocalDate.of(2026, 11, 26);
        assertTrue(calendar.isTradingDay(d, "china"), "中国当天是交易日");
        assertFalse(calendar.isTradingDay(d, "us"), "美国感恩节休市");
        assertFalse(calendar.isTradingDay(d, "qdii"), "QDII 必须两边都开");
    }

    @Test
    @DisplayName("中国假日、美国开市 → QDII 不可投（10-01 国庆）")
    void chinaHolidayBlocksQdii() {
        LocalDate d = LocalDate.of(2026, 10, 1);
        assertFalse(calendar.isTradingDay(d, "china"));
        assertTrue(calendar.isTradingDay(d, "us"));
        assertFalse(calendar.isTradingDay(d, "qdii"));
    }

    @Test
    @DisplayName("两边都开 → QDII 可投（12-07 周一）")
    void bothOpenAllowsQdii() {
        assertTrue(calendar.isTradingDay(LocalDate.of(2026, 12, 7), "qdii"));
    }

    @Test
    @DisplayName("周末两边都不开")
    void weekend() {
        assertFalse(calendar.isTradingDay(LocalDate.of(2026, 12, 5), "qdii"));
        assertFalse(calendar.isTradingDay(LocalDate.of(2026, 12, 6), "china"));
    }

    @Test
    @DisplayName("缺年份数据：判定为非交易日、可查询到缺失，且顺延不会死循环")
    void missingYearDoesNotGuess() {
        assertFalse(calendar.hasYearData("china", 2028));
        assertFalse(calendar.isTradingDay(LocalDate.of(2028, 1, 3), "china"),
                "缺数据不能当成普通工作日");
        assertEquals(LocalDate.of(2028, 1, 3),
                calendar.nextTradingDay(LocalDate.of(2028, 1, 3), "china"),
                "找不到交易日时返回原日期，不能死循环");
        assertEquals(0, calendar.countTradingDaysInMonth(2028, 1, "china"));
    }

    @Test
    @DisplayName("中国交易日数：10 月排除国庆假日与周末")
    void countChinaTradingDays() {
        // 2026-10 共 22 个工作日；10-01/02/05/06/07 为假日（03/04 是周末）
        assertEquals(17, calendar.countTradingDaysInMonth(2026, 10, "china"));
    }
}