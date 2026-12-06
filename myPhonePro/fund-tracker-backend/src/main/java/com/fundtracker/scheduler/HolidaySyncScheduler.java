package com.fundtracker.scheduler;

import com.fundtracker.service.HolidaySyncService;
import com.fundtracker.service.MonitorLogService;
import com.fundtracker.service.TradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.concurrent.CompletableFuture;

/**
 * 节假日同步定时任务（2026-12-06）。
 *
 * - 每月 1 日 03:17 从外部接口同步当年 + 下一年的中国/美国节假日；
 * - 应用启动时若发现当年数据缺失，异步补拉一次（不阻塞启动）；
 * - 失败只记录、不清空已有数据，下月自动重试；也可通过管理接口手动触发。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HolidaySyncScheduler {

    private final HolidaySyncService holidaySyncService;
    private final TradingCalendar tradingCalendar;
    private final MonitorLogService monitorLogService;

    @Scheduled(cron = "0 17 3 1 * ?")
    public void monthlySync() {
        runSync("每月定时同步");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        CompletableFuture.runAsync(() -> {
            int year = LocalDate.now().getYear();
            boolean missing = !tradingCalendar.hasYearData("china", year)
                    || !tradingCalendar.hasYearData("us", year);
            if (missing) {
                runSync("启动补拉（当年数据缺失）");
            }
        });
    }

    /** 与手动接口共用同一入口；结果写监控日志 */
    public void runSync(String trigger) {
        long startMs = System.currentTimeMillis();
        try {
            HolidaySyncService.SyncResult result = holidaySyncService.syncAll();
            monitorLogService.record("节假日同步", result.success(),
                    System.currentTimeMillis() - startMs,
                    trigger + "：" + result.message());
        } catch (Exception e) {
            log.error("节假日同步失败", e);
            monitorLogService.record("节假日同步", false,
                    System.currentTimeMillis() - startMs,
                    trigger + "失败：" + e.getMessage());
        }
    }
}