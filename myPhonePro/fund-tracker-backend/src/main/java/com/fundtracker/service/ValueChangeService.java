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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;

/**
 * 资产变动统计（本周 / 本月 / 本年）。
 *
 * 口径（2026-12-04 用户确认，最终版）：
 * 1. 区间用自然周期：本周=本周一、本月=1 日、本年=1 月 1 日。
 * 2. 百分比 = 区间盈亏 ÷ 本金。本金 = 区间开始时已持有资产的市值 + 区间内新投入的钱。
 *    这是「我的资产赚了/亏了百分之几」，不是标的净值涨跌：
 *    低位加仓摊薄亏损会如实反映（用户 2026-12-04 例：盈亏 -500 ÷ 本金 20000）。
 * 3. 期初市值用区间开始时的净值/币价，不用原始成本——老仓位在区间内的涨跌
 *    已经算进分子，分母必须同一时点才自洽。
 * 4. 期初份额 = 当前份额 − 区间内交易净份额。迁入/手工维护的份额没有买入记录，
 *    必须天然留在期初，否则会被当成凭空多出来的市值（2026-12-04 BTC +660% 事故）。
 * 5. 区间开始时还没有的持仓：期初市值记 0，把迁入成本与区间投入一起算作本金。
 * 6. 现金与稳定币不计入（2026-12-03 用户口径）。
 * 7. 已到账的现金分红加回收益；已转复投的分红不加（份额已体现，加会双算）。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ValueChangeService {

    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final HoldingRepository holdingRepository;
    private final FundNavRecordRepository fundNavRecordRepository;
    private final TransactionRepository transactionRepository;
    private final ManualAssetRepository manualAssetRepository;
    private final DividendEventRepository dividendEventRepository;
    private final HoldingSnapshotRepository holdingSnapshotRepository;

    public ValueChangeDTO getValueChange(String userId) {
        List<Holding> holdings = holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc(userId);
        List<ManualAsset> manualAssets = manualAssetRepository.findByUserId(userId);

        if (holdings.isEmpty() && manualAssets.isEmpty()) {
            return ValueChangeDTO.builder()
                    .currentValue(ZERO)
                    .periods(Map.of())
                    .build();
        }

        // 总资产（含现金）只用于展示，不参与变动计算
        BigDecimal currentValue = holdings.stream()
                .map(h -> nz(h.getMarketValue()))
                .reduce(ZERO, BigDecimal::add);
        for (ManualAsset ma : manualAssets) {
            currentValue = currentValue.add(nz(ma.getAmount()));
        }

        // 按持仓聚合交易记录（升序，一次取回）
        Map<String, List<Transaction>> txByHolding = new HashMap<>();
        for (Transaction t : transactionRepository.findByUserIdOrderByDateDesc(userId)) {
            txByHolding.computeIfAbsent(t.getHoldingId(), k -> new ArrayList<>()).add(t);
        }
        for (List<Transaction> list : txByHolding.values()) {
            Collections.reverse(list); // descending → ascending
        }

        List<DividendEvent> dividends = dividendEventRepository.findByUserIdOrderByDateDesc(userId);

        LocalDate today = LocalDate.now();
        Map<String, ValueChangeDTO.PeriodChange> periods = new LinkedHashMap<>();
        periods.put("week", computePeriodChange(holdings, txByHolding, dividends, today.with(DayOfWeek.MONDAY), today));
        periods.put("month", computePeriodChange(holdings, txByHolding, dividends, today.withDayOfMonth(1), today));
        periods.put("year", computePeriodChange(holdings, txByHolding, dividends, today.withDayOfYear(1), today));

        return ValueChangeDTO.builder()
                .currentValue(currentValue)
                .periods(periods)
                .build();
    }

    private ValueChangeDTO.PeriodChange computePeriodChange(
            List<Holding> holdings,
            Map<String, List<Transaction>> txByHolding,
            List<DividendEvent> dividends,
            LocalDate start,
            LocalDate today) {

        BigDecimal totalBase = ZERO;   // 本金合计（期初市值 + 区间投入）
        BigDecimal totalChange = ZERO; // 区间盈亏合计
        List<ValueChangeDTO.HoldingDetail> details = new ArrayList<>();

        for (Holding h : holdings) {
            List<Transaction> txs = txByHolding.getOrDefault(h.getId(), List.of());
            BigDecimal shares = nz(h.getShares());
            BigDecimal currentMV = nz(h.getMarketValue());
            String code = h.getCode();

            BigDecimal dividend = dividendInRange(dividends, h.getId(), start, today);
            BigDecimal migratedCost = migratedCostOf(h, txs);
            boolean existsAtStart = existedAtStart(h.getId(), txs, start);

            BigDecimal pastMV;
            BigDecimal netInvest;
            BigDecimal change;
            String basis;

            if (!existsAtStart) {
                // 区间开始时这个持仓还不存在：期初市值 0，本金 = 迁入成本 + 区间内投入。
                // 前提是它至少有价格历史；连价格都没有的持仓，用「市值 − 本金」会把
                // 历史累计盈亏误报成区间收益，所以直接记 0。
                if (findEarliestNav(code).isEmpty()) {
                    pastMV = ZERO;
                    netInvest = ZERO;
                    change = ZERO;
                    basis = "manual";
                } else {
                    pastMV = ZERO;
                    netInvest = migratedCost.add(netBuyInRange(txs, start));
                    change = currentMV.subtract(netInvest).add(dividend);
                    basis = "fund";
                }
            } else {
                // 找区间开始时的价格：优先 ≤ start 的净值/币价
                Optional<FundNavRecord> navAtStart = findNav(code, start);
                LocalDate effectiveDate = start;
                BigDecimal price = null;
                boolean priceEstimated = false;

                if (navAtStart.isPresent() && positive(navAtStart.get().getUnitNav())) {
                    price = navAtStart.get().getUnitNav();
                } else {
                    // 期初日没有价格（典型：加密价格历史从上线后才积累）
                    // → 用最早一条记录做近似期初，区间随之缩短，前端标「估算」
                    Optional<FundNavRecord> earliest = findEarliestNav(code);
                    if (earliest.isPresent() && positive(earliest.get().getUnitNav())) {
                        price = earliest.get().getUnitNav();
                        effectiveDate = earliest.get().getNavDate();
                        priceEstimated = true;
                    }
                }

                if (price == null) {
                    // 完全没有任何价格历史：不报收益，也不进分母
                    pastMV = ZERO;
                    netInvest = ZERO;
                    change = ZERO;
                    basis = "manual";
                } else {
                    // 期初份额 = 当前份额 − 区间内交易净份额（迁入/手工份额天然留在期初）
                    BigDecimal pastShares = shares.subtract(shareDeltaInRange(txs, effectiveDate));
                    pastMV = pastShares.multiply(price).setScale(2, RoundingMode.HALF_UP);
                    netInvest = netBuyInRange(txs, effectiveDate);
                    change = currentMV.subtract(pastMV).subtract(netInvest).add(dividend);
                    basis = priceEstimated ? "nav" : "fund";
                }
            }

            BigDecimal base = pastMV.add(netInvest);
            BigDecimal percent = base.compareTo(ZERO) > 0
                    ? change.divide(base, 4, RoundingMode.HALF_UP).multiply(HUNDRED)
                    : ZERO;

            if (currentMV.compareTo(ZERO) > 0 || change.compareTo(ZERO) != 0 || base.compareTo(ZERO) > 0) {
                details.add(ValueChangeDTO.HoldingDetail.builder()
                        .holdingId(h.getId())
                        .name(h.getName())
                        .code(code)
                        .change(change.setScale(2, RoundingMode.HALF_UP))
                        .percent(percent.setScale(2, RoundingMode.HALF_UP))
                        .currentValue(currentMV)
                        .pastValue(pastMV.setScale(2, RoundingMode.HALF_UP))
                        .basis(basis)
                        .build());
            }

            totalChange = totalChange.add(change);
            totalBase = totalBase.add(base);
        }

        BigDecimal totalPercent = totalBase.compareTo(ZERO) > 0
                ? totalChange.divide(totalBase, 4, RoundingMode.HALF_UP).multiply(HUNDRED)
                : ZERO;

        return ValueChangeDTO.PeriodChange.builder()
                .change(totalChange.setScale(2, RoundingMode.HALF_UP))
                .percent(totalPercent.setScale(2, RoundingMode.HALF_UP))
                .pastValue(totalBase.setScale(2, RoundingMode.HALF_UP))
                .details(details)
                .build();
    }

    private Optional<FundNavRecord> findNav(String code, LocalDate date) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        return fundNavRecordRepository
                .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(code, date);
    }

    private Optional<FundNavRecord> findEarliestNav(String code) {
        if (code == null || code.isBlank()) {
            return Optional.empty();
        }
        return fundNavRecordRepository.findTopByFundCodeOrderByNavDateAsc(code);
    }

    /**
     * 持仓是否在区间开始时就已存在。
     * 用最早交易与最早持仓快照中较早的那个作为「出现日期」；
     * 没有交易也没有快照的持仓（纯手工/迁入且从未建过快照）视为区间内新建。
     */
    private boolean existedAtStart(String holdingId, List<Transaction> txsAsc, LocalDate start) {
        LocalDate first = txsAsc.isEmpty() ? null : txsAsc.get(0).getDate();
        Optional<HoldingSnapshot> firstSnap =
                holdingSnapshotRepository.findByHoldingIdOrderBySnapshotDateAsc(holdingId).stream().findFirst();
        if (firstSnap.isPresent()) {
            LocalDate snapDate = firstSnap.get().getSnapshotDate();
            if (first == null || snapDate.isBefore(first)) {
                first = snapDate;
            }
        }
        return first != null && !first.isAfter(start);
    }

    /**
     * 迁入本金 = 当前净投入 − 全部交易净额。
     * 迁入持仓（冷钱包转入等）没有买入交易，成本在建仓时手工录入，
     * 差额就是那笔本金；区间开始时持仓还不存在时，它要算进本期投入。
     */
    private BigDecimal migratedCostOf(Holding h, List<Transaction> txsAsc) {
        BigDecimal allNet = ZERO;
        for (Transaction t : txsAsc) {
            if (t.getType() == TransactionType.buy) {
                allNet = allNet.add(nz(t.getTotal()));
            } else if (t.getType() == TransactionType.sell) {
                allNet = allNet.subtract(nz(t.getTotal()));
            }
        }
        BigDecimal migrated = nz(h.getNetInvestment()).subtract(allNet);
        return migrated.compareTo(ZERO) > 0 ? migrated : ZERO;
    }

    /** from 及之后的交易份额变动合计（buy/reinvest/bonus_share 加，sell 减）。txs 升序 */
    private BigDecimal shareDeltaInRange(List<Transaction> txsAsc, LocalDate from) {
        BigDecimal delta = ZERO;
        for (Transaction t : txsAsc) {
            if (t.getDate().isBefore(from)) {
                continue;
            }
            if (t.getType() == TransactionType.sell) {
                delta = delta.subtract(nz(t.getQuantity()));
            } else {
                delta = delta.add(nz(t.getQuantity()));
            }
        }
        return delta;
    }

    /** from 及之后的净投入 = 买入总额 − 卖出总额（分红复投不算新增本金）。txs 升序 */
    private BigDecimal netBuyInRange(List<Transaction> txsAsc, LocalDate from) {
        BigDecimal net = ZERO;
        for (Transaction t : txsAsc) {
            if (t.getDate().isBefore(from)) {
                continue;
            }
            if (t.getType() == TransactionType.buy) {
                net = net.add(nz(t.getTotal()));
            } else if (t.getType() == TransactionType.sell) {
                net = net.subtract(nz(t.getTotal()));
            }
        }
        return net;
    }

    /** 区间内已到账的现金分红（复投的分红已体现在份额里，不重复加） */
    private BigDecimal dividendInRange(List<DividendEvent> dividends, String holdingId,
                                       LocalDate start, LocalDate today) {
        BigDecimal sum = ZERO;
        for (DividendEvent d : dividends) {
            if (!holdingId.equals(d.getHoldingId())) {
                continue;
            }
            if (d.getDate().isBefore(start) || d.getDate().isAfter(today)) {
                continue;
            }
            if (d.getType() != EventType.payout || d.getStatus() != EventStatus.distributed) {
                continue;
            }
            if (Boolean.TRUE.equals(d.getConverted())) {
                continue;
            }
            sum = sum.add(nz(d.getAmount()));
        }
        return sum;
    }

    private boolean positive(BigDecimal v) {
        return v != null && v.signum() > 0;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? ZERO : v;
    }
}