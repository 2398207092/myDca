package com.fundtracker.service;

import com.fundtracker.model.dto.ValueChangeDTO;
import com.fundtracker.model.entity.FundNavRecord;
import com.fundtracker.model.entity.Holding;
import com.fundtracker.model.entity.ManualAsset;
import com.fundtracker.model.entity.Transaction;
import com.fundtracker.model.enums.TransactionType;
import com.fundtracker.repository.FundNavRecordRepository;
import com.fundtracker.repository.HoldingRepository;
import com.fundtracker.repository.ManualAssetRepository;
import com.fundtracker.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * ValueChangeService 单元测试（2026-12-03）。
 *
 * 口径（用户 2026-12-03 确认）：
 * 1. 本周 / 本月 / 本年只统计投资资产（基金 / 股票 / 黄金 / 加密持仓）的真实收益；
 *    现金与稳定币不再计入变动，也不进百分比分母。
 * 2. 删除「数字货币」手动汇总行，加密持仓逐只列出。
 * 3. 无价格历史的持仓变动记 0，不把本金当收益（原实现会把当前市值当涨跌）。
 *
 * 这些用例专门守住上面三条，避免再出现「BTC 迁入 holdings 后显示 -97% 假亏损」。
 */
@ExtendWith(MockitoExtension.class)
class ValueChangeServiceTest {

    @Mock private HoldingRepository holdingRepository;
    @Mock private FundNavRecordRepository fundNavRecordRepository;
    @Mock private TransactionRepository transactionRepository;
    @Mock private ManualAssetRepository manualAssetRepository;

    private ValueChangeService service;

    private static final LocalDate TODAY = LocalDate.now();
    private static final LocalDate WEEK_AGO = TODAY.minusDays(7);

    @BeforeEach
    void setUp() {
        service = new ValueChangeService(
                holdingRepository, fundNavRecordRepository, transactionRepository, manualAssetRepository);

        lenient().when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc(anyString()))
                .thenReturn(List.of());
        lenient().when(transactionRepository.findByUserIdOrderByDateDesc(anyString()))
                .thenReturn(List.of());
        lenient().when(manualAssetRepository.findByUserId(anyString()))
                .thenReturn(List.of());
        lenient().when(fundNavRecordRepository
                        .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(anyString(), any()))
                .thenReturn(Optional.empty());
        lenient().when(fundNavRecordRepository.findTopByFundCodeOrderByNavDateAsc(anyString()))
                .thenReturn(Optional.empty());
    }

    @Nested
    @DisplayName("现金与稳定币不再计入变动")
    class CashExcluded {

        @Test
        @DisplayName("现金/稳定币不出现在明细，也不进合计与百分比分母")
        void cashAndStablecoinExcluded() {
            // 基金：100 份，期初净值 100 → 期初市值 10000；当前 10100；期间无净投入
            Holding fund = holding("h-fund", "基金A", "000001", "100", "10100");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(fund));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1"))
                    .thenReturn(List.of(tx("h-fund", TODAY.minusDays(20), TransactionType.buy, "100", "10000")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("000001"), any()))
                    .thenReturn(Optional.of(nav("000001", TODAY.minusDays(10), "100")));

            // 现金 50000 + 稳定币 USDT 15000：都应被排除在变动之外
            when(manualAssetRepository.findByUserId("u1")).thenReturn(List.of(
                    manual("m-cash", "现金", "cash", "CNY", "50000"),
                    manual("m-usdt", "USDT 余额", "crypto", "USDT", "15000")));

            ValueChangeDTO result = service.getValueChange("u1");
            ValueChangeDTO.PeriodChange week = result.getPeriods().get("week");

            // 变动只来自基金：10100 - 10000 = 100；百分比 100/10000 = 1.00%
            assertEquals(0, new BigDecimal("100").compareTo(week.getChange()),
                    "现金变动不应计入合计，实际：" + week.getChange());
            assertEquals(0, new BigDecimal("1.00").compareTo(week.getPercent()),
                    "百分比分母不应包含现金，实际：" + week.getPercent());
            assertEquals(0, new BigDecimal("10000").compareTo(week.getPastValue()));

            assertTrue(week.getDetails().stream().noneMatch(d -> "现金".equals(d.getName())),
                    "明细不应再显示现金行");
            assertTrue(week.getDetails().stream().noneMatch(d -> "数字货币".equals(d.getName())),
                    "明细不应再显示数字货币汇总行");
            assertTrue(week.getDetails().stream().noneMatch(d -> d.getHoldingId().startsWith("manual:")),
                    "手动资产行应全部移出变动明细");

            // 总资产口径不变：持仓 10100 + 现金 50000 + USDT 15000
            assertEquals(0, new BigDecimal("75100").compareTo(result.getCurrentValue()),
                    "currentValue 仍应是包含现金的总资产");
        }

        @Test
        @DisplayName("只有现金没有持仓时：变动为 0、明细为空，而不是拿现金余额冒充涨跌")
        void onlyCashMeansNoChange() {
            when(manualAssetRepository.findByUserId("u1")).thenReturn(List.of(
                    manual("m-cash", "现金", "cash", "CNY", "50000")));

            ValueChangeDTO result = service.getValueChange("u1");

            ValueChangeDTO.PeriodChange week = result.getPeriods().get("week");
            assertEquals(0, BigDecimal.ZERO.compareTo(week.getChange()));
            assertEquals(0, BigDecimal.ZERO.compareTo(week.getPercent()));
            assertTrue(week.getDetails().isEmpty());
        }
    }

    @Nested
    @DisplayName("加密持仓逐只计算、删除汇总行")
    class CryptoHoldings {

        @Test
        @DisplayName("BTC 有期初净值：按真实收益计算并单独列出")
        void btcUsesHistoricalNav() {
            Holding btc = holding("h-btc", "比特币", "BTC", "0.01", "4200");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(btc));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1"))
                    .thenReturn(List.of(tx("h-btc", TODAY.minusDays(40), TransactionType.buy, "0.01", "4000")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("BTC"), any()))
                    .thenReturn(Optional.of(nav("BTC", TODAY.minusDays(10), "400000")));

            // 只有稳定币余额，不应再出现「数字货币」行
            when(manualAssetRepository.findByUserId("u1")).thenReturn(List.of(
                    manual("m-usdt", "USDT 余额", "crypto", "USDT", "155")));

            ValueChangeDTO input = service.getValueChange("u1");
            List<ValueChangeDTO.HoldingDetail> details = input.getPeriods().get("week").getDetails();

            assertEquals(1, details.size(), "加密持仓应逐只列出，且不再有手动汇总行");
            ValueChangeDTO.HoldingDetail btcDetail = details.get(0);
            assertEquals("比特币", btcDetail.getName());
            // 0.01 × 400000 = 4000；4200 - 4000 - 0 = 200
            assertEquals(0, new BigDecimal("200").compareTo(btcDetail.getChange()),
                    "BTC 应按期初净值算涨跌，实际：" + btcDetail.getChange());
            assertEquals(0, new BigDecimal("5.00").compareTo(btcDetail.getPercent()));
            assertEquals("fund", btcDetail.getBasis());
        }

        @Test
        @DisplayName("完全没有价格历史：变动记 0，绝不把当前市值当收益")
        void noHistoryMeansZero() {
            Holding btc = holding("h-btc", "比特币", "BTC", "0.01", "4200");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(btc));

            ValueChangeDTO input = service.getValueChange("u1");
            ValueChangeDTO.PeriodChange week = input.getPeriods().get("week");
            ValueChangeDTO.HoldingDetail detail = week.getDetails().get(0);

            assertEquals(0, BigDecimal.ZERO.compareTo(detail.getChange()), "无基准时不能虚报收益");
            assertEquals(0, BigDecimal.ZERO.compareTo(week.getChange()));
            assertEquals("manual", detail.getBasis());
            // 无历史基准的持仓不参与百分比分母
            assertEquals(0, BigDecimal.ZERO.compareTo(week.getPastValue()));
        }

        @Test
        @DisplayName("期初无净值但有上线后的最早记录：用最早记录做近似期初并标注估算")
        void earliestNavUsedAsEstimate() {
            Holding btc = holding("h-btc", "比特币", "BTC", "0.01", "4200");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(btc));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1"))
                    .thenReturn(List.of(tx("h-btc", TODAY.minusDays(4), TransactionType.buy, "0.01", "4100")));
            // 7 天前没有记录，3 天前才上线第一条价格
            when(fundNavRecordRepository.findTopByFundCodeOrderByNavDateAsc("BTC"))
                    .thenReturn(Optional.of(nav("BTC", TODAY.minusDays(3), "410000")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");
            ValueChangeDTO.HoldingDetail detail = week.getDetails().get(0);

            // 近似基准日 = 3 天前：期初份额 0.01、期初市值 4100、期间净投入 0 → 变动 100
            assertEquals(0, new BigDecimal("100").compareTo(detail.getChange()));
            assertEquals(0, new BigDecimal("4100").compareTo(detail.getPastValue()));
            assertEquals("nav", detail.getBasis(), "用近似期初时必须标注估算");
        }
    }

    @Nested
    @DisplayName("基金真实收益口径保持不变")
    class FundRealReturn {

        @Test
        @DisplayName("有交易：当前市值 − 期初市值 − 期间净投入")
        void realReturnSubtractsNetInvestment() {
            Holding fund = holding("h-fund", "基金A", "000001", "100", "200");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(fund));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    // repository 返回降序，服务端会 reverse 成升序
                    tx("h-fund", TODAY.minusDays(3), TransactionType.buy, "50", "60"),
                    tx("h-fund", TODAY.minusDays(30), TransactionType.buy, "100", "100")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("000001"), any()))
                    .thenReturn(Optional.of(nav("000001", TODAY.minusDays(10), "1.2")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");

            // 期初市值 100×1.2 = 120；期间净投入 60；200 − 120 − 60 = 20
            assertEquals(0, new BigDecimal("20").compareTo(week.getChange()));
            assertEquals(0, new BigDecimal("180").compareTo(week.getPastValue()));
            assertEquals(0, new BigDecimal("11.11").compareTo(week.getPercent()));
        }

        @Test
        @DisplayName("卖出份额从期初份额中扣除")
        void sellReducesPastShares() {
            Holding fund = holding("h-fund", "基金A", "000001", "60", "130");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(fund));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    // repository 返回降序，服务端会 reverse 成升序
                    tx("h-fund", TODAY.minusDays(20), TransactionType.sell, "40", "90"),
                    tx("h-fund", TODAY.minusDays(30), TransactionType.buy, "100", "200")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("000001"), any()))
                    .thenReturn(Optional.of(nav("000001", TODAY.minusDays(10), "2")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");

            // 期初份额 100 − 40 = 60；期初市值 120；期间净投入 0；130 − 120 = 10
            assertEquals(0, new BigDecimal("10").compareTo(week.getChange()));
        }
    }

    // ---------- builders ----------

    private Holding holding(String id, String name, String code, String shares, String marketValue) {
        return Holding.builder()
                .id(id)
                .name(name)
                .code(code)
                .shares(new BigDecimal(shares))
                .marketValue(new BigDecimal(marketValue))
                .deleted(false)
                .build();
    }

    private Transaction tx(String holdingId, LocalDate date, TransactionType type,
                           String quantity, String total) {
        return Transaction.builder()
                .holdingId(holdingId)
                .date(date)
                .type(type)
                .quantity(new BigDecimal(quantity))
                .total(new BigDecimal(total))
                .build();
    }

    private FundNavRecord nav(String code, LocalDate date, String unitNav) {
        return FundNavRecord.builder()
                .fundCode(code)
                .navDate(date)
                .unitNav(new BigDecimal(unitNav))
                .build();
    }

    private ManualAsset manual(String id, String name, String type, String assetCode, String amount) {
        return ManualAsset.builder()
                .id(id)
                .name(name)
                .type(type)
                .assetCode(assetCode)
                .amount(new BigDecimal(amount))
                .build();
    }
}