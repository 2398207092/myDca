package com.fundtracker.controller;

import com.fundtracker.model.dto.ApiResponse;
import com.fundtracker.service.AdminAccessService;
import com.fundtracker.service.HolidaySyncService;
import com.fundtracker.service.TradingCalendar;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 节假日日历状态与手动同步（2026-12-06，仅管理员）。
 * GET  /api/holidays/status  各市场覆盖年份、条数、最近同步时间
 * POST /api/holidays/sync    立即同步当年 + 下一年
 */
@RestController
@RequestMapping("/api/holidays")
@RequiredArgsConstructor
public class HolidayController {

    private final AdminAccessService adminAccessService;
    private final HolidaySyncService holidaySyncService;
    private final TradingCalendar tradingCalendar;

    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status(HttpServletRequest request) {
        adminAccessService.check((String) request.getAttribute("userId"));
        Map<String, Object> out = new LinkedHashMap<>(holidaySyncService.status());
        int year = LocalDate.now().getYear();
        Map<String, Object> coverage = new LinkedHashMap<>();
        for (String market : new String[]{"china", "us", "qdii"}) {
            coverage.put(market, tradingCalendar.hasYearData(market, year));
        }
        out.put("currentYearReady", coverage);
        return ApiResponse.success(out);
    }

    @PostMapping("/sync")
    public ApiResponse<HolidaySyncService.SyncResult> sync(HttpServletRequest request) {
        adminAccessService.check((String) request.getAttribute("userId"));
        return ApiResponse.success(holidaySyncService.syncAll());
    }
}