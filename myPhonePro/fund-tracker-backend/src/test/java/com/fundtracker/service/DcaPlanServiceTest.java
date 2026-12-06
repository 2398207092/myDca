package com.fundtracker.service;

import com.fundtracker.exception.BusinessException;
import com.fundtracker.model.dto.*;
import com.fundtracker.model.entity.DcaPlan;
import com.fundtracker.model.entity.Holding;
import com.fundtracker.model.enums.DcaFrequency;
import com.fundtracker.model.enums.DcaPlanStatus;
import com.fundtracker.model.enums.HoldingType;
import com.fundtracker.repository.DcaPlanRepository;
import com.fundtracker.repository.HoldingRepository;
import com.fundtracker.repository.ManualAssetRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DcaPlanServiceTest {

    @Mock private DcaPlanRepository dcaPlanRepository;
    @Mock private HoldingRepository holdingRepository;
    @Mock private TransactionService transactionService;
    @Mock private com.fundtracker.repository.TransactionRepository transactionRepository;
    @Mock private FundNavScrapeService fundNavScrapeService;
    @Mock private TradingCalendar tradingCalendar;
    @Mock private com.fundtracker.repository.ManualAssetRepository manualAssetRepository;
    @Mock private com.fundtracker.service.ExchangeRateService exchangeRateService;
    @Mock private com.fundtracker.service.AccountService accountService;
    @Mock private com.fundtracker.service.CryptoPriceService cryptoPriceService;
    @Mock private com.fundtracker.repository.AccountRepository accountRepository;

    private DcaPlanService dcaPlanService;

    @BeforeEach
    void setUp() {
        dcaPlanService = new DcaPlanService(
                dcaPlanRepository, holdingRepository,
                transactionService, transactionRepository, fundNavScrapeService,
                tradingCalendar, manualAssetRepository, exchangeRateService, accountService,
                cryptoPriceService, accountRepository
        );
        // 2026-12-06：执行前会检查节假日数据是否覆盖当年；单测默认视为已配置
        // （部分用例的 plan 未填 tradingMarket，故用 nullable 匹配 null）
        org.mockito.Mockito.lenient()
                .when(tradingCalendar.hasYearData(org.mockito.ArgumentMatchers.nullable(String.class),
                        org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(true);
    }

    @Nested
    @DisplayName("inferTradingMarket 静态方法")
    class InferTradingMarket {

        @Test
        @DisplayName("美股返回 'us'")
        void usStock() {
            Holding h = Holding.builder().type(HoldingType.美股).build();
            assertEquals("us", DcaPlanService.inferTradingMarket(h));
        }

        @Test
        @DisplayName("基金返回 'china'")
        void fund() {
            Holding h = Holding.builder().type(HoldingType.fund).build();
            assertEquals("china", DcaPlanService.inferTradingMarket(h));
        }

        @Test
        @DisplayName("A股返回 'china'")
        void aStock() {
            Holding h = Holding.builder().type(HoldingType.A股).build();
            assertEquals("china", DcaPlanService.inferTradingMarket(h));
        }
    }

    @Nested
    @DisplayName("calculateBudget 预算计算")
    class CalculateBudget {

        @Test
        @DisplayName("无活跃计划 → 返回零预算")
        void noActivePlans() {
            when(dcaPlanRepository.findByUserId("user-1")).thenReturn(List.of());

            DcaBudgetVO result = dcaPlanService.calculateBudget(2026, 8, "user-1");

            assertEquals("2026-08", result.getMonth());
            assertEquals(0, result.getTradingDays());
            assertEquals(BigDecimal.ZERO, result.getTotalAmount());
            assertTrue(result.getPlans().isEmpty());
        }

        @Test
        @DisplayName("有活跃计划 → 正确计算预算")
        void withActivePlans() {
            Holding holding = Holding.builder().id("h-1").name("测试基金").type(HoldingType.fund).build();
            DcaPlan plan = DcaPlan.builder()
                    .id("p-1").holdingId("h-1").userId("user-1")
                    .amount(new BigDecimal("100")).frequency(DcaFrequency.daily)
                    .status(DcaPlanStatus.active).tradingMarket("china")
                    .build();

            when(dcaPlanRepository.findByUserId("user-1")).thenReturn(List.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            when(tradingCalendar.countTradingDaysInMonth(2026, 8, "china")).thenReturn(21);

            DcaBudgetVO result = dcaPlanService.calculateBudget(2026, 8, "user-1");

            // daily 频率 × 21 个交易日 = 2100
            assertEquals(21, result.getTradingDays());
            assertEquals(new BigDecimal("2100"), result.getTotalAmount());
            assertEquals(1, result.getPlans().size());
            assertEquals("测试基金", result.getPlans().get(0).getHoldingName());
            assertEquals(21, result.getPlans().get(0).getExecutions());
        }
    }

    @Nested
    @DisplayName("createPlan 创建定投计划")
    class CreatePlan {

        @Test
        @DisplayName("创建成功 → 返回 DcaPlanVO")
        void success() {
            Holding holding = Holding.builder().id("h-1").name("测试基金").type(HoldingType.fund).build();
            CreateDcaPlanReq req = new CreateDcaPlanReq();
            req.setHoldingId("h-1");
            req.setAmount(new BigDecimal("500"));
            req.setFrequency("weekly");
            req.setDay(1);

            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), eq("china"))).thenAnswer(i -> i.getArgument(0));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));

            DcaPlanVO result = dcaPlanService.createPlan(req, "user-1");

            assertEquals("h-1", result.getHoldingId());
            assertEquals("测试基金", result.getHoldingName());
            assertEquals(new BigDecimal("500"), result.getAmount());
            assertEquals("weekly", result.getFrequency());
            assertEquals("active", result.getStatus());
        }

        @Test
        @DisplayName("持仓不存在 → 抛异常")
        void holdingNotFound() {
            CreateDcaPlanReq req = new CreateDcaPlanReq();
            req.setHoldingId("h-404");

            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-404", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.createPlan(req, "user-1"));
        }

        @Test
        @DisplayName("频率值无效 → 抛异常")
        void invalidFrequency() {
            Holding holding = Holding.builder().id("h-1").name("测试基金").type(HoldingType.fund).build();
            CreateDcaPlanReq req = new CreateDcaPlanReq();
            req.setHoldingId("h-1");
            req.setAmount(new BigDecimal("500"));
            req.setFrequency("invalid_freq");

            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));

            assertThrows(BusinessException.class, () -> dcaPlanService.createPlan(req, "user-1"));
        }

        @Test
        @DisplayName("挂不存在的账户 → 抛异常（P1-29）")
        void accountNotFound() {
            Holding holding = Holding.builder().id("h-1").name("测试基金").type(HoldingType.fund).build();
            CreateDcaPlanReq req = new CreateDcaPlanReq();
            req.setHoldingId("h-1");
            req.setAmount(new BigDecimal("500"));
            req.setFrequency("weekly");
            req.setAccountId("acc-404");

            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            when(accountRepository.findByIdAndUserIdAndDeletedFalse("acc-404", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.createPlan(req, "user-1"));
        }

        @Test
        @DisplayName("挂他人的账户 → 抛异常（P1-29）")
        void accountBelongsToOtherUser() {
            Holding holding = Holding.builder().id("h-1").name("测试基金").type(HoldingType.fund).build();
            CreateDcaPlanReq req = new CreateDcaPlanReq();
            req.setHoldingId("h-1");
            req.setAmount(new BigDecimal("500"));
            req.setFrequency("weekly");
            req.setAccountId("acc-other");

            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            // 双条件查询查不到 = 他人账户（P1-29 的归属校验口径）
            when(accountRepository.findByIdAndUserIdAndDeletedFalse("acc-other", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.createPlan(req, "user-1"));
        }

        @Test
        @DisplayName("基金计划挂 CNY 账户 → 成功（P1-29 本位币匹配）")
        void fundPlanWithCnyAccount() {
            Holding holding = Holding.builder().id("h-1").name("测试基金").type(HoldingType.fund).build();
            CreateDcaPlanReq req = new CreateDcaPlanReq();
            req.setHoldingId("h-1");
            req.setAmount(new BigDecimal("500"));
            req.setFrequency("weekly");
            req.setAccountId("acc-cny");

            com.fundtracker.model.entity.Account acc = com.fundtracker.model.entity.Account.builder()
                    .id("acc-cny").userId("user-1").baseCurrency("CNY").build();

            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            when(accountRepository.findByIdAndUserIdAndDeletedFalse("acc-cny", "user-1")).thenReturn(Optional.of(acc));
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), eq("china"))).thenAnswer(i -> i.getArgument(0));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));

            DcaPlanVO result = dcaPlanService.createPlan(req, "user-1");
            assertEquals("acc-cny", result.getAccountId());
        }

        @Test
        @DisplayName("加密币计划挂 CNY 账户 → 抛异常（P1-29 本位币不匹配）")
        void cryptoPlanWithCnyAccount() {
            Holding holding = Holding.builder().id("h-btc").name("比特币").type(HoldingType.crypto).build();
            CreateDcaPlanReq req = new CreateDcaPlanReq();
            req.setHoldingId("h-btc");
            req.setAmount(new BigDecimal("7"));
            req.setFrequency("weekly");
            req.setAccountId("acc-cny");

            com.fundtracker.model.entity.Account acc = com.fundtracker.model.entity.Account.builder()
                    .id("acc-cny").userId("user-1").baseCurrency("CNY").build();

            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-btc", "user-1")).thenReturn(Optional.of(holding));
            when(accountRepository.findByIdAndUserIdAndDeletedFalse("acc-cny", "user-1")).thenReturn(Optional.of(acc));

            assertThrows(BusinessException.class, () -> dcaPlanService.createPlan(req, "user-1"));
        }
    }

    @Nested
    @DisplayName("listPlans 查询计划列表")
    class ListPlans {

        @Test
        @DisplayName("指定 holdingId → 过滤查询")
        void filterByHoldingId() {
            DcaPlan plan = DcaPlan.builder().id("p-1").holdingId("h-1").frequency(DcaFrequency.monthly).status(DcaPlanStatus.active).build();
            when(dcaPlanRepository.findByHoldingIdAndUserIdOrderByCreatedAtDesc("h-1", "user-1"))
                    .thenReturn(List.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.empty());

            List<DcaPlanVO> result = dcaPlanService.listPlans("h-1", "user-1");

            assertEquals(1, result.size());
            assertEquals("p-1", result.get(0).getId());
        }

        @Test
        @DisplayName("holdingId 为空 → 查全部")
        void allPlans() {
            when(dcaPlanRepository.findByUserId("user-1")).thenReturn(List.of());

            List<DcaPlanVO> result = dcaPlanService.listPlans(null, "user-1");

            assertTrue(result.isEmpty());
        }
    }

    @Nested
    @DisplayName("getPlan 查询单个计划")
    class GetPlan {

        @Test
        @DisplayName("计划存在 → 返回 VO")
        void planFound() {
            DcaPlan plan = DcaPlan.builder().id("p-1").holdingId("h-1").frequency(DcaFrequency.monthly).status(DcaPlanStatus.active).build();
            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.empty());

            DcaPlanVO result = dcaPlanService.getPlan("p-1", "user-1");

            assertEquals("p-1", result.getId());
        }

        @Test
        @DisplayName("计划不存在 → 抛异常")
        void planNotFound() {
            when(dcaPlanRepository.findByIdAndUserId("p-404", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.getPlan("p-404", "user-1"));
        }
    }

    @Nested
    @DisplayName("updatePlan 更新计划")
    class UpdatePlan {

        @Test
        @DisplayName("更新金额 → 成功")
        void updateAmount() {
            DcaPlan plan = DcaPlan.builder().id("p-1").amount(new BigDecimal("500")).frequency(DcaFrequency.monthly).status(DcaPlanStatus.active).build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setAmount(new BigDecimal("1000"));

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse(any(), eq("user-1"))).thenReturn(Optional.empty());

            DcaPlanVO result = dcaPlanService.updatePlan("p-1", req, "user-1");

            assertEquals(new BigDecimal("1000"), result.getAmount());
        }

        @Test
        @DisplayName("暂停计划 → status 变为 paused")
        void pausePlan() {
            DcaPlan plan = DcaPlan.builder().id("p-1").status(DcaPlanStatus.active).frequency(DcaFrequency.monthly).build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setStatus("paused");

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse(any(), eq("user-1"))).thenReturn(Optional.empty());

            DcaPlanVO result = dcaPlanService.updatePlan("p-1", req, "user-1");

            assertEquals("paused", result.getStatus());
        }

        @Test
        @DisplayName("恢复计划 → 重新计算下次执行日")
        void resumePlan() {
            DcaPlan plan = DcaPlan.builder().id("p-1").status(DcaPlanStatus.paused).tradingMarket("china").frequency(DcaFrequency.monthly).build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setStatus("active");

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), eq("china"))).thenReturn(LocalDate.of(2026, 8, 3));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse(any(), eq("user-1"))).thenReturn(Optional.empty());

            DcaPlanVO result = dcaPlanService.updatePlan("p-1", req, "user-1");

            assertEquals("active", result.getStatus());
            assertEquals(LocalDate.of(2026, 8, 3), result.getNextExecutionDate());
        }

        @Test
        @DisplayName("终止计划 → 设置 endedAt")
        void endPlan() {
            DcaPlan plan = DcaPlan.builder().id("p-1").status(DcaPlanStatus.active).frequency(DcaFrequency.monthly).build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setStatus("ended");

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse(any(), eq("user-1"))).thenReturn(Optional.empty());

            DcaPlanVO result = dcaPlanService.updatePlan("p-1", req, "user-1");

            assertEquals("ended", result.getStatus());
            assertEquals(LocalDate.now(), result.getEndedAt());
        }

        @Test
        @DisplayName("计划不存在 → 抛异常")
        void planNotFound() {
            when(dcaPlanRepository.findByIdAndUserId("p-404", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.updatePlan("p-404", new UpdateDcaPlanReq(), "user-1"));
        }

        @Test
        @DisplayName("修改频率 → 重算下次执行日（修复前不重算）")
        void updateFrequencyRecalculatesNextExecutionDate() {
            DcaPlan plan = DcaPlan.builder()
                    .id("p-1").holdingId("h-1")
                    .frequency(DcaFrequency.monthly).day(10)
                    .status(DcaPlanStatus.active).tradingMarket("china")
                    .nextExecutionDate(LocalDate.of(2026, 11, 10))
                    .build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setFrequency("daily");

            stubUpdate(plan);
            // 交易日历透传，便于断言原始计算结果
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), anyString()))
                    .thenAnswer(i -> i.getArgument(0));

            DcaPlanVO result = dcaPlanService.updatePlan("p-1", req, "user-1");

            assertEquals("daily", result.getFrequency());
            assertNull(result.getDay(), "切到每日应清空扣款日");
            assertEquals(LocalDate.now().plusDays(1), result.getNextExecutionDate());
        }

        @Test
        @DisplayName("只改金额 → 下次执行日保持不变")
        void updateAmountKeepsNextExecutionDate() {
            LocalDate originalNext = LocalDate.of(2026, 11, 10);
            DcaPlan plan = DcaPlan.builder()
                    .id("p-1").holdingId("h-1").amount(new BigDecimal("500"))
                    .frequency(DcaFrequency.monthly).day(10)
                    .status(DcaPlanStatus.active).tradingMarket("china")
                    .nextExecutionDate(originalNext)
                    .build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setAmount(new BigDecimal("800"));

            stubUpdate(plan);

            DcaPlanVO result = dcaPlanService.updatePlan("p-1", req, "user-1");

            assertEquals(new BigDecimal("800"), result.getAmount());
            assertEquals(originalNext, result.getNextExecutionDate());
        }

        @Test
        @DisplayName("暂停中的计划改频率 → 不动下次执行日")
        void pausedPlanDoesNotRecalculate() {
            LocalDate originalNext = LocalDate.of(2026, 11, 10);
            DcaPlan plan = DcaPlan.builder()
                    .id("p-1").holdingId("h-1")
                    .frequency(DcaFrequency.monthly).day(10)
                    .status(DcaPlanStatus.paused).tradingMarket("china")
                    .nextExecutionDate(originalNext)
                    .build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setFrequency("daily");

            stubUpdate(plan);

            DcaPlanVO result = dcaPlanService.updatePlan("p-1", req, "user-1");

            assertEquals(originalNext, result.getNextExecutionDate());
        }

        @Test
        @DisplayName("非法频率 → 抛业务异常（而非 500）")
        void invalidFrequency() {
            DcaPlan plan = DcaPlan.builder().id("p-1").frequency(DcaFrequency.monthly)
                    .status(DcaPlanStatus.active).build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setFrequency("bogus");

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));

            assertThrows(BusinessException.class, () -> dcaPlanService.updatePlan("p-1", req, "user-1"));
        }

        @Test
        @DisplayName("扣款日超出当前频率范围 → 抛业务异常")
        void invalidDay() {
            DcaPlan plan = DcaPlan.builder().id("p-1").frequency(DcaFrequency.weekly)
                    .status(DcaPlanStatus.active).build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setDay(15); // 每周只接受 1~7

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));

            assertThrows(BusinessException.class, () -> dcaPlanService.updatePlan("p-1", req, "user-1"));
        }

        @Test
        @DisplayName("改挂不存在的账户 → 抛异常，accountId 保持原值（P1-29）")
        void updateAccountNotFound() {
            DcaPlan plan = DcaPlan.builder().id("p-1").holdingId("h-1")
                    .frequency(DcaFrequency.monthly).status(DcaPlanStatus.active)
                    .accountId("acc-old").build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setAccountId("acc-404");

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(accountRepository.findByIdAndUserIdAndDeletedFalse("acc-404", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.updatePlan("p-1", req, "user-1"));
            assertEquals("acc-old", plan.getAccountId(), "校验失败时 accountId 不得被改动");
        }

        @Test
        @DisplayName("改挂他人账户 → 抛异常（P1-29）")
        void updateAccountBelongsToOtherUser() {
            DcaPlan plan = DcaPlan.builder().id("p-1").holdingId("h-1")
                    .frequency(DcaFrequency.monthly).status(DcaPlanStatus.active).build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setAccountId("acc-other");

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(accountRepository.findByIdAndUserIdAndDeletedFalse("acc-other", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.updatePlan("p-1", req, "user-1"));
        }

        @Test
        @DisplayName("空串清除账户 → 不触发校验（P1-29）")
        void updateAccountBlankClearsWithoutValidation() {
            DcaPlan plan = DcaPlan.builder().id("p-1").holdingId("h-1")
                    .frequency(DcaFrequency.monthly).status(DcaPlanStatus.active)
                    .accountId("acc-old").build();
            UpdateDcaPlanReq req = new UpdateDcaPlanReq();
            req.setAccountId("  ");

            stubUpdate(plan);

            DcaPlanVO result = dcaPlanService.updatePlan("p-1", req, "user-1");

            assertNull(result.getAccountId(), "空串应清除账户关联");
            verifyNoInteractions(accountRepository);
        }

        private void stubUpdate(DcaPlan plan) {
            when(dcaPlanRepository.findByIdAndUserId(plan.getId(), "user-1")).thenReturn(Optional.of(plan));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse(any(), eq("user-1"))).thenReturn(Optional.empty());
        }
    }

    @Nested
    @DisplayName("nextOccurrence 计算下一个符合设置的日期")
    class NextOccurrence {

        /** 2026-10-13 是周二 */
        private final LocalDate tue = LocalDate.of(2026, 10, 13);

        @Test
        @DisplayName("前置自检：基准日确实是周二")
        void anchorIsTuesday() {
            assertEquals(DayOfWeek.TUESDAY, tue.getDayOfWeek());
        }

        @Test
        @DisplayName("daily → 明天")
        void daily() {
            assertEquals(LocalDate.of(2026, 10, 14),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.daily, null));
        }

        @Test
        @DisplayName("weekly 指定明天(周三) → 明天；这条正是修复前会错 7 天的用例")
        void weeklyTomorrow() {
            assertEquals(LocalDate.of(2026, 10, 14),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.weekly, 3));
        }

        @Test
        @DisplayName("weekly 指定今天(周二) → 下周二（今天不算）")
        void weeklyToday() {
            assertEquals(LocalDate.of(2026, 10, 20),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.weekly, 2));
        }

        @Test
        @DisplayName("weekly 指定已过的周一 → 下周一")
        void weeklyPassedDay() {
            assertEquals(LocalDate.of(2026, 10, 19),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.weekly, 1));
        }

        @Test
        @DisplayName("weekly 指定本周日 → 本周日")
        void weeklySunday() {
            assertEquals(LocalDate.of(2026, 10, 18),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.weekly, 7));
        }

        @Test
        @DisplayName("weekly 未给扣款日 → 加一周")
        void weeklyNullDay() {
            assertEquals(LocalDate.of(2026, 10, 20),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.weekly, null));
        }

        @Test
        @DisplayName("biweekly → 加两周")
        void biweekly() {
            assertEquals(LocalDate.of(2026, 10, 27),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.biweekly, null));
        }

        @Test
        @DisplayName("monthly 指定本月未到的 15 日 → 本月 15 日")
        void monthlyThisMonth() {
            assertEquals(LocalDate.of(2026, 10, 15),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.monthly, 15));
        }

        @Test
        @DisplayName("monthly 指定本月已过的 10 日 → 下月 10 日")
        void monthlyPassedDay() {
            assertEquals(LocalDate.of(2026, 11, 10),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.monthly, 10));
        }

        @Test
        @DisplayName("monthly 指定今天(13 日) → 下月 13 日（今天不算）")
        void monthlyToday() {
            assertEquals(LocalDate.of(2026, 11, 13),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.monthly, 13));
        }

        @Test
        @DisplayName("monthly 指定 31 日 → 本月 31 日")
        void monthly31st() {
            assertEquals(LocalDate.of(2026, 10, 31),
                    DcaPlanService.nextOccurrence(tue, DcaFrequency.monthly, 31));
        }

        @Test
        @DisplayName("monthly 指定 31 日但下月只有 28 天 → 钳制到下月末日")
        void monthlyClamped() {
            LocalDate jan31 = LocalDate.of(2026, 1, 31);
            assertEquals(LocalDate.of(2026, 2, 28),
                    DcaPlanService.nextOccurrence(jan31, DcaFrequency.monthly, 31));
        }
    }

    @Nested
    @DisplayName("deletePlan 删除计划")
    class DeletePlan {

        @Test
        @DisplayName("删除成功")
        void success() {
            DcaPlan plan = DcaPlan.builder().id("p-1").build();
            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            doNothing().when(dcaPlanRepository).delete(plan);

            dcaPlanService.deletePlan("p-1", "user-1");

            verify(dcaPlanRepository).delete(plan);
        }

        @Test
        @DisplayName("计划不存在 → 抛异常")
        void planNotFound() {
            when(dcaPlanRepository.findByIdAndUserId("p-404", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.deletePlan("p-404", "user-1"));
        }
    }

    @Nested
    @DisplayName("executePlan 执行定投")
    class ExecutePlan {

        @Test
        @DisplayName("当日防重 → 同一计划同一天二次执行被拒绝，不创建交易")
        void rejectDuplicateExecutionSameDay() {
            Holding holding = Holding.builder()
                    .id("h-1").name("测试基金").code("000001")
                    .type(HoldingType.fund).build();
            DcaPlan plan = DcaPlan.builder()
                    .id("p-1").holdingId("h-1").userId("user-1")
                    .amount(new BigDecimal("500")).frequency(DcaFrequency.monthly)
                    .status(DcaPlanStatus.active).tradingMarket("china")
                    .totalInvested(BigDecimal.ZERO).totalShares(BigDecimal.ZERO)
                    .totalExecutions(0).nextExecutionDate(LocalDate.of(2026, 8, 3))
                    .build();

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            // 当日已有该计划的定投交易（此前已执行过一期）
            when(transactionRepository.existsByDcaPlanIdAndDate(eq("p-1"), any(LocalDate.class))).thenReturn(true);

            assertThrows(BusinessException.class, () -> dcaPlanService.executePlan("p-1", "user-1"));
            // 关键断言：未创建任何交易（钱未动）
            verify(transactionService, never()).createTransaction(any(CreateTransactionReq.class), anyString());
        }

        @Test
        @DisplayName("执行成功 → 创建交易并更新统计")
        void success() {
            Holding holding = Holding.builder()
                    .id("h-1").name("测试基金").code("000001")
                    .type(HoldingType.fund).build();
            DcaPlan plan = DcaPlan.builder()
                    .id("p-1").holdingId("h-1").userId("user-1")
                    .amount(new BigDecimal("500")).frequency(DcaFrequency.monthly)
                    .status(DcaPlanStatus.active).tradingMarket("china")
                    .totalInvested(BigDecimal.ZERO).totalShares(BigDecimal.ZERO)
                    .totalExecutions(0).nextExecutionDate(LocalDate.of(2026, 8, 3))
                    .build();

            FundNavScrapeService.LatestNavResult nav =
                    new FundNavScrapeService.LatestNavResult(new BigDecimal("2.5"), LocalDate.of(2026, 7, 31), 1);
            TransactionDTO txDto = new TransactionDTO();
            txDto.setId("tx-1");

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            when(fundNavScrapeService.getLatestNavBefore("000001", LocalDate.now())).thenReturn(nav);
            when(transactionService.createTransaction(any(CreateTransactionReq.class), eq("user-1"))).thenReturn(txDto);
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), eq("china")))
                    .thenReturn(LocalDate.of(2026, 9, 1));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));

            DcaExecutionResultVO result = dcaPlanService.executePlan("p-1", "user-1");

            // 份额 = (500 - 500×0.15%手续费) / 2.5 = 499.25 / 2.5 = 199.7
            assertEquals("tx-1", result.getTransactionId());
            assertEquals(new BigDecimal("500"), result.getAmount());
            assertEquals(0, new BigDecimal("199.7").compareTo(result.getQuantity()));
            assertEquals(new BigDecimal("2.5"), result.getNavPrice());

            // 计划统计更新
            assertEquals(new BigDecimal("500"), plan.getTotalInvested());
            assertEquals(0, new BigDecimal("199.7").compareTo(plan.getTotalShares()));
            assertEquals(1, plan.getTotalExecutions());
            assertEquals(LocalDate.of(2026, 9, 1), plan.getNextExecutionDate());
        }

        @Test
        @DisplayName("加密币定投 → 优先使用实时取价（而非持仓日更价）")
        void cryptoUsesLivePrice() {
            Holding holding = Holding.builder()
                    .id("h-btc").name("比特币").code("BTC")
                    .type(HoldingType.crypto).quotePrice(new BigDecimal("600000"))
                    .build();
            DcaPlan plan = DcaPlan.builder()
                    .id("p-btc").holdingId("h-btc").userId("user-1")
                    .amount(new BigDecimal("7")).frequency(DcaFrequency.weekly)
                    .status(DcaPlanStatus.active).tradingMarket("crypto")
                    .totalInvested(BigDecimal.ZERO).totalShares(BigDecimal.ZERO)
                    .totalExecutions(0).nextExecutionDate(LocalDate.of(2026, 11, 2))
                    .accountId(null)
                    .build();

            TransactionDTO txDto = new TransactionDTO();
            txDto.setId("tx-btc");

            when(dcaPlanRepository.findByIdAndUserId("p-btc", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-btc", "user-1")).thenReturn(Optional.of(holding));
            // 实时价 550000；日更价是 600000 —— 应使用实时的 550000
            when(cryptoPriceService.fetchLiveUsdtPrice("BTC")).thenReturn(new BigDecimal("550000"));
            com.fundtracker.model.dto.ExchangeRateDTO rate = new com.fundtracker.model.dto.ExchangeRateDTO();
            rate.setPair("USD/CNY");
            rate.setRate(new BigDecimal("6.7"));
            when(exchangeRateService.listAll()).thenReturn(java.util.List.of(rate));
            when(transactionService.createTransaction(any(CreateTransactionReq.class), eq("user-1"))).thenReturn(txDto);
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), eq("crypto")))
                    .thenReturn(LocalDate.of(2026, 11, 9));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));

            DcaExecutionResultVO result = dcaPlanService.executePlan("p-btc", "user-1");

            // 币数 = 7 / 550000 = 0.00001273（8 位）；navPrice 返回原始 USDT 价（人民币折算在入库时做）
            assertEquals(0, new BigDecimal("0.00001273").compareTo(result.getQuantity()));
            assertEquals(0, new BigDecimal("550000").compareTo(result.getNavPrice()));
        }

        @Test
        @DisplayName("加密币定投 → 实时取价失败时回退持仓日更价")
        void cryptoFallbackToStoredPrice() {
            Holding holding = Holding.builder()
                    .id("h-btc").name("比特币").code("BTC")
                    .type(HoldingType.crypto).quotePrice(new BigDecimal("600000"))
                    .build();
            DcaPlan plan = DcaPlan.builder()
                    .id("p-btc").holdingId("h-btc").userId("user-1")
                    .amount(new BigDecimal("7")).frequency(DcaFrequency.weekly)
                    .status(DcaPlanStatus.active).tradingMarket("crypto")
                    .totalInvested(BigDecimal.ZERO).totalShares(BigDecimal.ZERO)
                    .totalExecutions(0).nextExecutionDate(LocalDate.of(2026, 11, 2))
                    .accountId(null)
                    .build();

            TransactionDTO txDto = new TransactionDTO();
            txDto.setId("tx-btc");

            when(dcaPlanRepository.findByIdAndUserId("p-btc", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-btc", "user-1")).thenReturn(Optional.of(holding));
            when(cryptoPriceService.fetchLiveUsdtPrice("BTC")).thenReturn(null);
            com.fundtracker.model.dto.ExchangeRateDTO rate = new com.fundtracker.model.dto.ExchangeRateDTO();
            rate.setPair("USD/CNY");
            rate.setRate(new BigDecimal("6.7"));
            when(exchangeRateService.listAll()).thenReturn(java.util.List.of(rate));
            when(transactionService.createTransaction(any(CreateTransactionReq.class), eq("user-1"))).thenReturn(txDto);
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), eq("crypto")))
                    .thenReturn(LocalDate.of(2026, 11, 9));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));

            DcaExecutionResultVO result = dcaPlanService.executePlan("p-btc", "user-1");

            // 回退日更价 600000：7 / 600000 = 0.00001167；navPrice 返回 USDT 原始价
            assertEquals(0, new BigDecimal("0.00001167").compareTo(result.getQuantity()));
            assertEquals(0, new BigDecimal("600000").compareTo(result.getNavPrice()));
        }

        @Test
        @DisplayName("加密币定投 → totalInvested 累加人民币折算额而非 USDT（P1-21）")
        void cryptoTotalInvestedInCny() {
            Holding holding = Holding.builder()
                    .id("h-btc").name("比特币").code("BTC")
                    .type(HoldingType.crypto).quotePrice(new BigDecimal("600000"))
                    .build();
            DcaPlan plan = DcaPlan.builder()
                    .id("p-btc").holdingId("h-btc").userId("user-1")
                    .amount(new BigDecimal("7")).frequency(DcaFrequency.weekly)
                    .status(DcaPlanStatus.active).tradingMarket("crypto")
                    .totalInvested(BigDecimal.ZERO).totalShares(BigDecimal.ZERO)
                    .totalExecutions(0).nextExecutionDate(LocalDate.of(2026, 11, 2))
                    .accountId(null)
                    .build();

            TransactionDTO txDto = new TransactionDTO();
            txDto.setId("tx-btc");

            when(dcaPlanRepository.findByIdAndUserId("p-btc", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-btc", "user-1")).thenReturn(Optional.of(holding));
            when(cryptoPriceService.fetchLiveUsdtPrice("BTC")).thenReturn(new BigDecimal("550000"));
            com.fundtracker.model.dto.ExchangeRateDTO rate = new com.fundtracker.model.dto.ExchangeRateDTO();
            rate.setPair("USD/CNY");
            rate.setRate(new BigDecimal("6.7"));
            when(exchangeRateService.listAll()).thenReturn(java.util.List.of(rate));
            when(transactionService.createTransaction(any(CreateTransactionReq.class), eq("user-1"))).thenReturn(txDto);
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), eq("crypto")))
                    .thenReturn(LocalDate.of(2026, 11, 9));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));

            dcaPlanService.executePlan("p-btc", "user-1");

            // 修复前：totalInvested = 7（USDT 直接累加）；修复后 = 7 × 6.7 = 46.90（人民币）
            assertEquals(0, new BigDecimal("46.90").compareTo(plan.getTotalInvested()),
                    "totalInvested 必须是人民币折算额，实际 " + plan.getTotalInvested());
            assertEquals(1, plan.getTotalExecutions());
        }

        @Test
        @DisplayName("基金定投 → totalInvested 仍按人民币金额累加（P1-21 回归）")
        void fundTotalInvestedUnchanged() {
            Holding holding = Holding.builder()
                    .id("h-1").name("测试基金").code("000001")
                    .type(HoldingType.fund).build();
            DcaPlan plan = DcaPlan.builder()
                    .id("p-1").holdingId("h-1").userId("user-1")
                    .amount(new BigDecimal("500")).frequency(DcaFrequency.monthly)
                    .status(DcaPlanStatus.active).tradingMarket("china")
                    .totalInvested(BigDecimal.ZERO).totalShares(BigDecimal.ZERO)
                    .totalExecutions(0).nextExecutionDate(LocalDate.of(2026, 8, 3))
                    .build();

            FundNavScrapeService.LatestNavResult nav =
                    new FundNavScrapeService.LatestNavResult(new BigDecimal("2.5"), LocalDate.of(2026, 7, 31), 1);
            TransactionDTO txDto = new TransactionDTO();
            txDto.setId("tx-1");

            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            when(fundNavScrapeService.getLatestNavBefore("000001", LocalDate.now())).thenReturn(nav);
            when(transactionService.createTransaction(any(CreateTransactionReq.class), eq("user-1"))).thenReturn(txDto);
            when(tradingCalendar.nextTradingDay(any(LocalDate.class), eq("china")))
                    .thenReturn(LocalDate.of(2026, 9, 1));
            when(dcaPlanRepository.save(any(DcaPlan.class))).thenAnswer(i -> i.getArgument(0));

            dcaPlanService.executePlan("p-1", "user-1");

            assertEquals(0, new BigDecimal("500").compareTo(plan.getTotalInvested()));
        }

        @Test
        @DisplayName("计划已暂停 → 抛异常")
        void planPaused() {
            DcaPlan plan = DcaPlan.builder().id("p-1").status(DcaPlanStatus.paused).build();
            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));

            assertThrows(BusinessException.class, () -> dcaPlanService.executePlan("p-1", "user-1"));
        }

        @Test
        @DisplayName("计划已终止 → 抛异常")
        void planEnded() {
            DcaPlan plan = DcaPlan.builder().id("p-1").status(DcaPlanStatus.ended).build();
            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));

            assertThrows(BusinessException.class, () -> dcaPlanService.executePlan("p-1", "user-1"));
        }

        @Test
        @DisplayName("持仓不存在 → 抛异常")
        void holdingNotFound() {
            DcaPlan plan = DcaPlan.builder().id("p-1").holdingId("h-404").status(DcaPlanStatus.active).build();
            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-404", "user-1")).thenReturn(Optional.empty());

            assertThrows(BusinessException.class, () -> dcaPlanService.executePlan("p-1", "user-1"));
        }

        @Test
        @DisplayName("无法获取净值 → 抛异常")
        void noNavData() {
            Holding holding = Holding.builder().id("h-1").code("000001").type(HoldingType.fund).build();
            DcaPlan plan = DcaPlan.builder().id("p-1").holdingId("h-1").status(DcaPlanStatus.active).build();
            when(dcaPlanRepository.findByIdAndUserId("p-1", "user-1")).thenReturn(Optional.of(plan));
            when(holdingRepository.findByIdAndUserIdAndDeletedFalse("h-1", "user-1")).thenReturn(Optional.of(holding));
            when(fundNavScrapeService.getLatestNavBefore("000001", LocalDate.now())).thenReturn(null);

            assertThrows(BusinessException.class, () -> dcaPlanService.executePlan("p-1", "user-1"));
        }
    }
}