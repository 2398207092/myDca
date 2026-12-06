package com.fundtracker.scheduler;

import com.fundtracker.model.entity.DcaPlan;
import com.fundtracker.model.enums.DcaPlanStatus;
import com.fundtracker.repository.DcaPlanRepository;
import com.fundtracker.service.DcaPlanService;
import com.fundtracker.service.HoldingService;
import com.fundtracker.service.MonitorLogService;
import com.fundtracker.service.TradingCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

/**
 * 定投定时任务
 * 每天 10:00（北京时间）检查所有活跃定投计划，执行到期的计划，并联动刷新持仓指标
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DcaScheduler {

    private final DcaPlanRepository dcaPlanRepository;
    private final DcaPlanService dcaPlanService;
    private final TradingCalendar tradingCalendar;
    private final HoldingService holdingService;
    private final MonitorLogService monitorLogService;

    @Scheduled(cron = "0 0 10 * * ?")
    public void processDcaPlans() {
        long startMs = System.currentTimeMillis();
        LocalDate today = LocalDate.now();
        log.info("[定投定时任务] 开始执行, 日期={}", today);

        // 查询所有活跃且到期（或已过期）的计划
        List<DcaPlan> duePlans = dcaPlanRepository
                .findByStatusAndNextExecutionDateLessThanEqual(DcaPlanStatus.active, today);

        if (duePlans.isEmpty()) {
            log.info("[定投定时任务] 无到期计划");
            monitorLogService.record("定投执行", true, System.currentTimeMillis() - startMs, "无到期计划");
            return;
        }

        int successCount = 0;
        int failCount = 0;
        int calendarSkipped = 0;

        for (DcaPlan plan : duePlans) {
            // 2026-12-06：节假日数据缺失时不猜、不执行（缺数据 ≠ 不放假）
            if (!tradingCalendar.hasYearData(plan.getTradingMarket(), today.getYear())) {
                calendarSkipped++;
                log.warn("[定投定时任务] 计划 {} 市场 {} 缺少 {} 年节假日数据，已暂停执行",
                        plan.getId(), plan.getTradingMarket(), today.getYear());
                continue;
            }
            // 检查今天是否为该计划市场的交易日
            if (!tradingCalendar.isTradingDay(today, plan.getTradingMarket())) {
                log.debug("定投计划 {} 市场 {} 今日非交易日, 跳过", plan.getId(), plan.getTradingMarket());
                continue;
            }

            try {
                dcaPlanService.executePlan(plan.getId(), plan.getUserId());
                successCount++;
                log.info("定投计划 {} 自动执行成功", plan.getId());

                // 定投买入后，刷新该持仓的份额、市值、成本、分红预测等指标
                try {
                    holdingService.refreshSingleHolding(plan.getHoldingId());
                } catch (Exception e) {
                    log.error("定投后刷新持仓 {} 指标失败: {}", plan.getHoldingId(), e.getMessage());
                }
            } catch (Exception e) {
                failCount++;
                log.error("定投计划 {} 自动执行失败: {}", plan.getId(), e.getMessage());
            }
        }

        log.info("[定投定时任务] 执行完毕, 成功={}, 失败={}, 因日历缺数据跳过={}",
                successCount, failCount, calendarSkipped);
        monitorLogService.record("定投执行", failCount == 0, System.currentTimeMillis() - startMs,
                String.format("成功%d个,失败%d个,日历缺数据跳过%d个",
                        successCount, failCount, calendarSkipped));
    }
}
