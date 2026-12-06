package com.fundtracker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fundtracker.common.HttpClientWrapper;
import com.fundtracker.model.entity.HolidayCalendar;
import com.fundtracker.repository.HolidayCalendarRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 节假日同步测试（2026-12-06）。
 * 覆盖：中国 holiday=true 才写入、美国过滤哥伦布/退伍军人日、保留耶稣受难日、
 * 复活节算法、接口失败不写库。
 */
@ExtendWith(MockitoExtension.class)
class HolidaySyncServiceTest {

    @Mock private HolidayCalendarRepository repository;
    @Mock private HttpClientWrapper http;
    @Mock private TradingCalendar tradingCalendar;

    private HolidaySyncService service;

    @BeforeEach
    void setUp() {
        service = new HolidaySyncService(repository, http, new ObjectMapper(), tradingCalendar);
    }

    @Test
    @DisplayName("耶稣受难日算法：2026=04-03，2027=03-26")
    void goodFriday() {
        assertEquals(LocalDate.of(2026, 4, 3), HolidaySyncService.goodFriday(2026));
        assertEquals(LocalDate.of(2027, 3, 26), HolidaySyncService.goodFriday(2027));
    }

    @Test
    @DisplayName("同步成功：中国只取放假日，美国排除哥伦布/退伍军人日并保留耶稣受难日")
    void syncParsesBothMarkets() {
        int year = 2027;
        when(http.getText(contains("timor"), any())).thenReturn(chinaJson(year));
        when(http.getText(contains("nager"), any())).thenReturn(usJson(year));
        when(repository.findByMarketAndHolidayDateBetween(anyString(), any(), any())).thenReturn(List.of());
        when(repository.saveAll(any())).thenAnswer(i -> i.getArgument(0));

        HolidaySyncService.SyncResult result = service.syncYears(List.of(year));

        assertTrue(result.success(), "两个源都成功时应无错误：" + result.errors());
        assertEquals(12, result.counts().get("china"));
        assertEquals(10, result.counts().get("us"));
        verify(tradingCalendar).reload();

        ArgumentCaptor<List<HolidayCalendar>> captor = ArgumentCaptor.forClass(List.class);
        verify(repository, times(2)).saveAll(captor.capture());
        List<HolidayCalendar> china = captor.getAllValues().get(0);
        List<HolidayCalendar> us = captor.getAllValues().get(1);

        // 中国：12 天放假日；补班 02-14 不写入
        assertEquals(12, china.size());
        assertTrue(china.stream().noneMatch(h -> h.getHolidayDate().equals(LocalDate.of(2027, 2, 14))),
                "调休补班的周日不应写入");
        assertTrue(china.stream().anyMatch(h -> h.getHolidayDate().equals(LocalDate.of(2027, 10, 1))));

        // 美国：哥布伦日 10-11、退伍军人节 11-11 排除；耶稣受难日 03-26 保留
        assertTrue(us.stream().noneMatch(h -> h.getHolidayDate().equals(LocalDate.of(2027, 10, 11))),
                "哥伦布日美股开市，不能排除");
        assertTrue(us.stream().noneMatch(h -> h.getHolidayDate().equals(LocalDate.of(2027, 11, 11))),
                "退伍军人节美股开市，不能排除");
        assertTrue(us.stream().anyMatch(h -> h.getHolidayDate().equals(LocalDate.of(2027, 3, 26))
                        && h.getName().contains("Good Friday")),
                "耶稣受难日必须保留");
        assertTrue(us.stream().anyMatch(h -> h.getHolidayDate().equals(LocalDate.of(2027, 11, 25))),
                "感恩节必须保留");
    }

    @Test
    @DisplayName("接口失败：不写库、不清空旧数据、返回失败")
    void fetchFailureKeepsOldData() {
        when(http.getText(contains("timor"), any())).thenReturn(null);
        when(http.getText(contains("nager"), any())).thenReturn(null);

        HolidaySyncService.SyncResult result = service.syncYears(List.of(2027));

        assertFalse(result.success());
        verify(repository, never()).saveAll(any());
        verify(repository, never()).deleteAllInBatch(any());
    }

    // ---------- 构造测试数据 ----------

    private String chinaJson(int year) {
        StringBuilder sb = new StringBuilder("{\"code\":0,\"holiday\":{");
        // 12 天放假日，覆盖春节/国庆等
        String[][] days = {
                {"01-01", "元旦"}, {"02-05", "除夕"}, {"02-06", "初一"},
                {"02-07", "初二"}, {"02-08", "初三"}, {"02-09", "初四"},
                {"02-10", "初五"}, {"04-05", "清明"}, {"05-01", "劳动节"},
                {"06-09", "端午"}, {"09-15", "中秋"}, {"10-01", "国庆"},
        };
        for (int i = 0; i < days.length; i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(days[i][0]).append("\":{\"holiday\":true,\"name\":\"")
                    .append(days[i][1]).append("\",\"date\":\"").append(year).append('-')
                    .append(days[i][0]).append("\"}");
        }
        // 一条补班：holiday=false
        sb.append(",\"02-14\":{\"holiday\":false,\"name\":\"春节后补班\",\"date\":\"")
                .append(year).append("-02-14\"}}}");
        return sb.toString();
    }

    private String usJson(int year) {
        return "[" +
                "{\"date\":\"" + year + "-01-01\",\"name\":\"New Year's Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-01-18\",\"name\":\"Martin Luther King, Jr. Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-02-15\",\"name\":\"Presidents Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-03-26\",\"name\":\"Good Friday\",\"global\":false,\"types\":[\"Public\"]}," +
                "{\"date\":\"" + year + "-05-31\",\"name\":\"Memorial Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-06-18\",\"name\":\"Juneteenth\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-07-05\",\"name\":\"Independence Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-09-06\",\"name\":\"Labor Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-10-11\",\"name\":\"Columbus Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-11-11\",\"name\":\"Veterans Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-11-25\",\"name\":\"Thanksgiving Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}," +
                "{\"date\":\"" + year + "-12-24\",\"name\":\"Christmas Day\",\"global\":true,\"types\":[\"Public\",\"Bank\"]}" +
                "]";
    }
}