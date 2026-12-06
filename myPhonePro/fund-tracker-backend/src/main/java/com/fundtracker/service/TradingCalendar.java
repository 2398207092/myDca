package com.fundtracker.service;

import com.fundtracker.model.entity.HolidayCalendar;
import com.fundtracker.repository.HolidayCalendarRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 交易日历（2026-12-06 改造）。
 *
 * 数据来源：数据库 holiday_calendar（由 HolidaySyncService 每月从外部接口同步），
 * 启动/同步后加载进内存；运行时不访问外部接口，也不读打包内的静态文件。
 *
 * 市场：
 * - china：中国法定节假日（周末另判）
 * - us：美股休市日（周末另判）
 * - qdii：中国交易日 ∩ 美国交易日（QDII 基金申购规则）
 * - crypto：365 天
 *
 * 缺数据保护：某市场某年在库中没有任何记录时，isTradingDay 返回 false，
 * 定投执行层会拒绝执行并提示，绝不把「没配置」当成「不放假」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TradingCalendar {

    private static final String CHINA = "china";
    private static final String US = "us";
    private static final String QDII = "qdii";
    private static final String CRYPTO = "crypto";
    /** 顺延查找上限，防止缺数据时死循环 */
    private static final int MAX_LOOKAHEAD_DAYS = 60;

    private final HolidayCalendarRepository holidayRepository;

    /** market → 放假日集合 */
    private volatile Map<String, Set<LocalDate>> cache = Map.of();

    @PostConstruct
    public void init() {
        try {
            reload();
        } catch (Exception e) {
            // 首次部署时表可能尚未建好，由同步任务完成后再次 reload
            log.warn("交易日历初始加载失败（等待同步后重试）: {}", e.getMessage());
            cache = Map.of();
        }
    }

    /** 从数据库重新加载（同步任务写入后调用） */
    public synchronized void reload() {
        List<HolidayCalendar> all;
        try {
            all = holidayRepository.findAll();
        } catch (Exception e) {
            log.warn("交易日历读取失败: {}", e.getMessage());
            return;
        }
        Map<String, Set<LocalDate>> next = new HashMap<>();
        for (HolidayCalendar row : all) {
            next.computeIfAbsent(row.getMarket(), k -> new HashSet<>()).add(row.getHolidayDate());
        }
        cache = next;
        log.info("交易日历加载成功: china={}天, us={}天",
                next.getOrDefault(CHINA, Set.of()).size(),
                next.getOrDefault(US, Set.of()).size());
    }

    /**
     * 指定市场在指定年份是否有日历数据。
     * qdii 需要中国与美国两边都覆盖。
     */
    public boolean hasYearData(String market, int year) {
        if (CRYPTO.equals(market)) {
            return true;
        }
        if (QDII.equals(market)) {
            return hasYearData(CHINA, year) && hasYearData(US, year);
        }
        Set<LocalDate> days = cache.getOrDefault(market, Set.of());
        if (days.isEmpty()) {
            return false;
        }
        LocalDate start = LocalDate.of(year, 1, 1);
        LocalDate end = LocalDate.of(year, 12, 31);
        return days.stream().anyMatch(d -> !d.isBefore(start) && !d.isAfter(end));
    }

    /**
     * 判断指定日期是否为指定市场的交易日。
     */
    public boolean isTradingDay(LocalDate date, String market) {
        if (CRYPTO.equals(market)) {
            return true;
        }
        DayOfWeek day = date.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        if (QDII.equals(market)) {
            return isTradingDay(date, CHINA) && isTradingDay(date, US);
        }
        if (!hasYearData(market, date.getYear())) {
            // 数据缺失不猜：按非交易日处理，执行层会给出明确提示
            return false;
        }
        Set<LocalDate> holidays = cache.getOrDefault(market, Set.of());
        return !holidays.contains(date);
    }

    /**
     * 返回指定日期起第一个交易日（含 date 本身）。
     * 缺数据时最多找 60 天，仍找不到则返回原日期，避免死循环；
     * 真正的拦截在执行层（DcaScheduler / executePlan）。
     */
    public LocalDate nextTradingDay(LocalDate date, String market) {
        LocalDate d = date;
        for (int i = 0; i < MAX_LOOKAHEAD_DAYS; i++) {
            if (isTradingDay(d, market)) {
                return d;
            }
            d = d.plusDays(1);
        }
        log.warn("{} 起 60 天内未找到 {} 市场交易日（节假日数据可能缺失）", date, market);
        return date;
    }

    /**
     * 返回指定日期前最近一个交易日（含 date 本身）。
     */
    public LocalDate previousTradingDay(LocalDate date, String market) {
        LocalDate d = date;
        for (int i = 0; i < MAX_LOOKAHEAD_DAYS; i++) {
            if (isTradingDay(d, market)) {
                return d;
            }
            d = d.minusDays(1);
        }
        log.warn("{} 前 60 天内未找到 {} 市场交易日（节假日数据可能缺失）", date, market);
        return date;
    }

    /**
     * 计算指定月份的交易天数。缺数据返回 0（预算层会显示 0 而不是虚高）。
     */
    public int countTradingDaysInMonth(int year, int month, String market) {
        if (CRYPTO.equals(market)) {
            return LocalDate.of(year, month, 1).lengthOfMonth();
        }
        if (!hasYearData(market, year)) {
            return 0;
        }
        int count = 0;
        LocalDate start = LocalDate.of(year, month, 1);
        LocalDate end = start.withDayOfMonth(start.lengthOfMonth());
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (isTradingDay(d, market)) {
                count++;
            }
        }
        return count;
    }

    /** 当前缓存里某市场的全部日期（仅供测试/诊断） */
    public Set<LocalDate> holidaysOf(String market) {
        return Collections.unmodifiableSet(cache.getOrDefault(market, Set.of()));
    }
}