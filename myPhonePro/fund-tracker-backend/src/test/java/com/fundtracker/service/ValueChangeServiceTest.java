package com.fundtracker.service;

import com.fundtracker.model.dto.ValueChangeDTO;
import com.fundtracker.model.entity.DividendEvent;
import com.fundtracker.model.entity.FundNavRecord;
import com.fundtracker.model.entity.Holding;
import com.fundtracker.model.entity.HoldingSnapshot;
import com.fundtracker.model.entity.ManualAsset;
import com.fundtracker.model.entity.Transaction;
import com.fundtracker.model.enums.EventStatus;
import com.fundtracker.model.enums.EventType;
import com.fundtracker.model.enums.TransactionType;
import com.fundtracker.repository.DividendEventRepository;
import com.fundtracker.repository.FundNavRecordRepository;
import com.fundtracker.repository.HoldingRepository;
import com.fundtracker.repository.HoldingSnapshotRepository;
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
import java.time.DayOfWeek;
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
 * ValueChangeService 单元测试（2026-12-04 口径定稿）。
 *
 * 口径：
 * 1. 自然周期：本周一 / 本月 1 日 / 本年 1 月 1 日；
 * 2. 百分比 = 区间盈亏 ÷ 本金，本金 = 期初市值 + 区间投入；
 * 3. 期初份额 = 当前份额 − 区间内交易净份额（迁入份额必须留在期初）；
 * 4. 区间开始时还不存在的持仓：期初市值 0，迁入成本 + 区间投入算本金；
 * 5. 现金与稳定币不计入；现金分红加回，复投分红不加。
 */
@ExtendWith(MockitoExtension.class)
class ValueChangeServiceTest {

    @Mock private HoldingRepository holdingRepository;
    @Mock private FundNavRecordRepository fundNavRecordRepository;
    @Mock private TransactionRepository transactionRepository;
    @Mock private ManualAssetRepository manualAssetRepository;
    @Mock private DividendEventRepository dividendEventRepository;
    @Mock private HoldingSnapshotRepository holdingSnapshotRepository;

    private ValueChangeService service;

    private static final LocalDate TODAY = LocalDate.now();
    private static final LocalDate WEEK_START = TODAY.with(DayOfWeek.MONDAY);
    private static final LocalDate MONTH_START = TODAY.withDayOfMonth(1);
    private static final LocalDate YEAR_START = TODAY.withDayOfYear(1);

    @BeforeEach
    void setUp() {
        service = new ValueChangeService(holdingRepository, fundNavRecordRepository, transactionRepository,
                manualAssetRepository, dividendEventRepository, holdingSnapshotRepository);

        lenient().when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc(anyString()))
                .thenReturn(List.of());
        lenient().when(transactionRepository.findByUserIdOrderByDateDesc(anyString())).thenReturn(List.of());
        lenient().when(manualAssetRepository.findByUserId(anyString())).thenReturn(List.of());
        lenient().when(dividendEventRepository.findByUserIdOrderByDateDesc(anyString())).thenReturn(List.of());
        lenient().when(holdingSnapshotRepository.findByHoldingIdOrderBySnapshotDateAsc(anyString()))
                .thenReturn(List.of());
        lenient().when(fundNavRecordRepository
                        .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(anyString(), any()))
                .thenReturn(Optional.empty());
        lenient().when(fundNavRecordRepository.findTopByFundCodeOrderByNavDateAsc(anyString()))
                .thenReturn(Optional.empty());
    }

    @Nested
    @DisplayName("用户例子：本周才买入两笔，百分比 = 盈亏 ÷ 投入本金")
    class UserExample {

        @Test
        @DisplayName("周一 1 万买净值 1.0、同日 1 万买净值 0.9，现净值 0.95 → +0.28%")
        void twoBuysInSameWeek() {
            // 份额 10,000 + 11,111.11 = 21,111.11，市值 21,111.11 × 0.95 = 20,055.55
            Holding h = holding("h1", "资产A", "A001", "21111.11", "20055.55", "20000");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(h));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    tx("h1", WEEK_START, TransactionType.buy, "11111.11", "10000"),
                    tx("h1", WEEK_START, TransactionType.buy, "10000", "10000")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("A001"), any()))
                    .thenReturn(Optional.of(nav("A001", WEEK_START, "0.9")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");

            // 期初份额 = 21111.11 − 21111.11 = 0 → 期初市值 0；本金 = 投入 20000
            assertEquals(0, new BigDecimal("55.55").compareTo(week.getChange()),
                    "盈亏应为当前市值 − 投入，实际：" + week.getChange());
            assertEquals(0, new BigDecimal("20000").compareTo(week.getPastValue()));
            assertEquals(0, new BigDecimal("0.28").compareTo(week.getPercent()),
                    "百分比应为 55.55 / 20000，实际：" + week.getPercent());
        }

        @Test
        @DisplayName("低位加仓摊薄：盈亏按总投入算，不是标的净值涨跌")
        void lowBuyDilutes() {
            // 同一资产：周初已持有价值 10000（净值 1.0，10000 份），周中跌到 0.9 又买 10000
            // 现净值 0.95：总市值 10000×0.95 + 11111.11×0.95 = 20055.55
            Holding h = holding("h1", "资产A", "A001", "21111.11", "20055.55", "20000");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(h));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    tx("h1", WEEK_START, TransactionType.buy, "11111.11", "10000"),
                    tx("h1", WEEK_START.minusDays(10), TransactionType.buy, "10000", "10000")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("A001"), any()))
                    .thenReturn(Optional.of(nav("A001", WEEK_START, "0.9")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");

            // 期初份额 10000、期初市值 9000；投入 10000；市值 20055.55
            // 盈亏 = 20055.55 − 9000 − 10000 = 1055.55；本金 = 19000
            assertEquals(0, new BigDecimal("1055.55").compareTo(week.getChange()));
            assertEquals(0, new BigDecimal("19000").compareTo(week.getPastValue()));
            assertEquals(0, new BigDecimal("5.56").compareTo(week.getPercent()));
        }
    }

    @Nested
    @DisplayName("迁入持仓（BTC）：期初份额不能被交易吃掉")
    class MigratedHolding {

        @Test
        @DisplayName("本周：迁入份额留在期初，变动不再虚增 +660%")
        void migratedSharesStayInPastValue() {
            // BTC：0.01318996 枚，市值 4547.15，成本 8417（迁入 8370.4 + 定投 46.6）
            Holding btc = holding("h-btc", "比特币", "BTC", "0.01318996", "4547.15", "8417");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(btc));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    // 本周一之前的一笔定投（迁入份额没有交易记录）
                    tx("h-btc", WEEK_START.minusDays(3), TransactionType.buy, "0.000135", "46.60")));
            // 本周一之前没有币价记录 → 用最早记录（今天的价格）近似
            when(fundNavRecordRepository.findTopByFundCodeOrderByNavDateAsc("BTC"))
                    .thenReturn(Optional.of(nav("BTC", TODAY.minusDays(1), "344700")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");
            ValueChangeDTO.HoldingDetail d = week.getDetails().stream()
                    .filter(x -> "比特币".equals(x.getName())).findFirst().orElseThrow();

            // 期初份额 = 0.01318996（迁入部分必须算进去），期初市值 ≈ 4547
            assertEquals(0, new BigDecimal("4546.58").compareTo(d.getPastValue()),
                    "期初市值应包含迁入份额，实际：" + d.getPastValue());
            // 变动只有十几块，绝不是几千
            assertTrue(week.getChange().abs().compareTo(new BigDecimal("10")) < 0,
                    "本周变动应接近 0，实际：" + week.getChange());
            assertTrue(week.getPercent().abs().compareTo(new BigDecimal("1")) < 0,
                    "本周百分比应接近 0，实际：" + week.getPercent());
            assertEquals("nav", d.getBasis(), "用近似期初价时必须标注估算");
        }

        @Test
        @DisplayName("本年：年初还没迁入 → 期初市值 0，迁入成本计入本金")
        void migratedWithinYearCountedAsInvested() {
            Holding btc = holding("h-btc", "比特币", "BTC", "0.01318996", "4547.15", "8417");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(btc));
            // 最早交易在本周（10 月底迁入后的第一期定投），说明年初还没有这个持仓
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    tx("h-btc", WEEK_START.minusDays(3), TransactionType.buy, "0.000135", "46.60")));
            when(fundNavRecordRepository.findTopByFundCodeOrderByNavDateAsc("BTC"))
                    .thenReturn(Optional.of(nav("BTC", TODAY.minusDays(1), "344700")));

            ValueChangeDTO.PeriodChange year = service.getValueChange("u1").getPeriods().get("year");

            // 迁入本金 = 8417 − 46.60 = 8370.40；本金 = 8370.40 + 46.60 = 8417
            assertEquals(0, new BigDecimal("8417.00").compareTo(year.getPastValue()),
                    "本年本金应为全部投入，实际：" + year.getPastValue());
            assertEquals(0, new BigDecimal("-3869.85").compareTo(year.getChange()),
                    "本年盈亏 = 4547.15 − 8417，实际：" + year.getChange());
            // −3869.85 / 8417 = −45.98%
            assertEquals(0, new BigDecimal("-45.98").compareTo(year.getPercent()));
        }
    }

    @Nested
    @DisplayName("分红：现金分红加回，复投不加")
    class Dividends {

        @Test
        @DisplayName("区间内已到账现金分红计入盈亏")
        void cashDividendAdded() {
            Holding fund = holding("h-fund", "基金A", "000001", "100", "100", "100");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(fund));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    tx("h-fund", WEEK_START.minusDays(30), TransactionType.buy, "100", "100")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("000001"), any()))
                    .thenReturn(Optional.of(nav("000001", WEEK_START, "1.0")));
            when(dividendEventRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    dividend("h-fund", TODAY.minusDays(1), EventType.payout, EventStatus.distributed, false, "10"),
                    dividend("h-fund", TODAY.minusDays(2), EventType.payout, EventStatus.distributed, true, "99"),
                    dividend("h-fund", TODAY.minusDays(3), EventType.payout, EventStatus.pending, false, "88")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");

            // 期初市值 100、投入 0、市值 100 → 本金变动 0；现金分红 10 计入 → +10
            assertEquals(0, new BigDecimal("10.00").compareTo(week.getChange()),
                    "只应加回已到账且未复投的分红，实际：" + week.getChange());
        }
    }

    @Nested
    @DisplayName("纯交易基金：真实收益口径回归")
    class FundRealReturn {

        @Test
        @DisplayName("期初市值 + 期间净投入作本金，亏损/盈利按金额算")
        void realReturn() {
            Holding fund = holding("h-fund", "基金A", "000001", "150", "200", "160");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(fund));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    tx("h-fund", WEEK_START.minusDays(2), TransactionType.buy, "50", "60"),
                    tx("h-fund", WEEK_START.minusDays(30), TransactionType.buy, "100", "100")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("000001"), any()))
                    .thenReturn(Optional.of(nav("000001", WEEK_START, "1.2")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");

            // 期初份额 100、市值 120；期间投入 60；当前 200
            // 盈亏 = 200 − 120 − 60 = 20；本金 = 180；百分比 = 11.11%
            assertEquals(0, new BigDecimal("20").compareTo(week.getChange()));
            assertEquals(0, new BigDecimal("180").compareTo(week.getPastValue()));
            assertEquals(0, new BigDecimal("11.11").compareTo(week.getPercent()));
        }

        @Test
        @DisplayName("卖出：期初份额要把卖出加回去")
        void sellAddsBackToPastShares() {
            Holding fund = holding("h-fund", "基金A", "000001", "60", "130", "110");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(fund));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    tx("h-fund", WEEK_START, TransactionType.sell, "40", "90"),
                    tx("h-fund", WEEK_START.minusDays(30), TransactionType.buy, "100", "200")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("000001"), any()))
                    .thenReturn(Optional.of(nav("000001", WEEK_START, "2.0")));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");

            // 期初份额 = 60 + 40 = 100，期初市值 200；期间净投入 −90；当前 130
            // 盈亏 = 130 − 200 + 90 = 20；本金 = 200 − 90 = 110
            assertEquals(0, new BigDecimal("20").compareTo(week.getChange()));
            assertEquals(0, new BigDecimal("110").compareTo(week.getPastValue()));
        }
    }

    @Nested
    @DisplayName("现金与稳定币不计入")
    class CashExcluded {

        @Test
        @DisplayName("现金/稳定币不出现在明细，也不进合计")
        void cashExcluded() {
            Holding fund = holding("h-fund", "基金A", "000001", "100", "10100", "10000");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(fund));
            when(transactionRepository.findByUserIdOrderByDateDesc("u1")).thenReturn(List.of(
                    tx("h-fund", WEEK_START.minusDays(20), TransactionType.buy, "100", "10000")));
            when(fundNavRecordRepository
                    .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(eq("000001"), any()))
                    .thenReturn(Optional.of(nav("000001", WEEK_START, "100")));
            when(manualAssetRepository.findByUserId("u1")).thenReturn(List.of(
                    manual("m-cash", "现金", "cash", "CNY", "50000"),
                    manual("m-usdt", "USDT", "crypto", "USDT", "15000")));

            ValueChangeDTO result = service.getValueChange("u1");
            ValueChangeDTO.PeriodChange week = result.getPeriods().get("week");

            assertTrue(week.getDetails().stream().noneMatch(d -> d.getHoldingId().startsWith("manual:")),
                    "手动资产不应出现在变动明细");
            assertTrue(week.getDetails().stream().noneMatch(d -> "现金".equals(d.getName())));
            // 总资产仍然含现金：10100 + 50000 + 15000
            assertEquals(0, new BigDecimal("75100").compareTo(result.getCurrentValue()));
            assertEquals(0, new BigDecimal("100").compareTo(week.getChange()));
        }
    }

    @Nested
    @DisplayName("无价格历史：不虚报收益")
    class NoPriceHistory {

        @Test
        @DisplayName("没有任何净值/币价 → 变动 0、不进分母")
        void noPriceMeansZero() {
            Holding btc = holding("h-btc", "比特币", "BTC", "0.01", "4200", "4000");
            when(holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc("u1"))
                    .thenReturn(List.of(btc));

            ValueChangeDTO.PeriodChange week = service.getValueChange("u1").getPeriods().get("week");

            assertEquals(0, BigDecimal.ZERO.compareTo(week.getChange()));
            assertEquals(0, BigDecimal.ZERO.compareTo(week.getPastValue()));
            assertEquals(0, BigDecimal.ZERO.compareTo(week.getPercent()));
        }
    }

    // ---------- builders ----------

    private Holding holding(String id, String name, String code,
                            String shares, String marketValue, String netInvestment) {
        return Holding.builder()
                .id(id)
                .name(name)
                .code(code)
                .shares(new BigDecimal(shares))
                .marketValue(new BigDecimal(marketValue))
                .netInvestment(new BigDecimal(netInvestment))
                .cost(new BigDecimal(netInvestment))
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

    private DividendEvent dividend(String holdingId, LocalDate date, EventType type,
                                   EventStatus status, boolean converted, String amount) {
        return DividendEvent.builder()
                .holdingId(holdingId)
                .date(date)
                .type(type)
                .status(status)
                .converted(converted)
                .amount(new BigDecimal(amount))
                .build();
    }
}