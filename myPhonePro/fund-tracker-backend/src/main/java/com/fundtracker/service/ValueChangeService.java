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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/**
 * 资产变动统计（本周 / 本月 / 本年）。
 *
 * 口径（2026-12-03 用户确认）：
 * - 只统计投资资产的真实收益：基金 / 股票 / 黄金 / 加密持仓；
 * - 现金与稳定币不计入变动，也不进百分比分母（它们只是余额，转入转出不是收益）；
 * - 加密持仓逐只列出，不再输出「数字货币」手动汇总行；
 * - 无价格历史时变动记 0，不把本金当收益；有上线后的最早记录时以最早记录为近似期初，
 *   前端按 basis=nav 标「估算」。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ValueChangeService {

    private final HoldingRepository holdingRepository;
    private final FundNavRecordRepository fundNavRecordRepository;
    private final TransactionRepository transactionRepository;
    private final ManualAssetRepository manualAssetRepository;

    public ValueChangeDTO getValueChange(String userId) {
        List<Holding> holdings = holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc(userId);
        List<ManualAsset> manualAssets = manualAssetRepository.findByUserId(userId);

        if (holdings.isEmpty() && manualAssets.isEmpty()) {
            return ValueChangeDTO.builder()
                    .currentValue(BigDecimal.ZERO)
                    .periods(Map.of())
                    .build();
        }

        // 当前总资产口径不变：持仓市值 + 手动资产（现金/稳定币/手填加密）——仅用于展示，不进变动
        BigDecimal currentValue = holdings.stream()
                .map(h -> h.getMarketValue() != null ? h.getMarketValue() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        for (ManualAsset ma : manualAssets) {
            if (ma.getAmount() != null) {
                currentValue = currentValue.add(ma.getAmount());
            }
        }

        // 按持仓聚合交易记录（升序，一次取回）
        Map<String, List<Transaction>> txByHolding = new HashMap<>();
        for (Transaction t : transactionRepository.findByUserIdOrderByDateDesc(userId)) {
            txByHolding.computeIfAbsent(t.getHoldingId(), k -> new ArrayList<>()).add(t);
        }
        for (List<Transaction> list : txByHolding.values()) {
            Collections.reverse(list); // descending → ascending
        }

        LocalDate today = LocalDate.now();
        Map<String, ValueChangeDTO.PeriodChange> periods = new LinkedHashMap<>();
        periods.put("week", computePeriodChange(holdings, txByHolding, today, 7));
        periods.put("month", computePeriodChange(holdings, txByHolding, today, 30));
        periods.put("year", computePeriodChange(holdings, txByHolding, today, 365));

        return ValueChangeDTO.builder()
                .currentValue(currentValue)
                .periods(periods)
                .build();
    }

    private ValueChangeDTO.PeriodChange computePeriodChange(
            List<Holding> holdings,
            Map<String, List<Transaction>> txByHolding,
            LocalDate today, int daysAgo) {

        LocalDate pastDate = today.minusDays(daysAgo);
        BigDecimal totalBase = BigDecimal.ZERO;   // 收益率分母基准合计（期初市值 + 期间净投入）
        BigDecimal totalChange = BigDecimal.ZERO; // 真实变动合计
        List<ValueChangeDTO.HoldingDetail> details = new ArrayList<>();

        // ===== 投资资产（基金 / 股票 / 黄金 / 加密持仓）：真实收益或净值估算 =====
        for (Holding h : holdings) {
            String code = h.getCode();
            BigDecimal shares = h.getShares() != null ? h.getShares() : BigDecimal.ZERO;
            BigDecimal currentMV = h.getMarketValue() != null ? h.getMarketValue() : BigDecimal.ZERO;
            List<Transaction> txs = txByHolding.getOrDefault(h.getId(), List.of());

            BigDecimal pastMV;
            BigDecimal base;
            BigDecimal change;
            String basis;

            boolean hasCode = code != null && !code.isBlank() && shares.compareTo(BigDecimal.ZERO) > 0;
            Optional<FundNavRecord> navOnOrBefore = hasCode
                    ? fundNavRecordRepository
                        .findTopByFundCodeAndNavDateLessThanEqualOrderByNavDateDesc(code, pastDate)
                    : Optional.empty();

            if (navOnOrBefore.isPresent() && navOnOrBefore.get().getUnitNav() != null) {
                // 有 ≤ 期初日的净值：正常口径。
                // 有交易 → 期初市值 + 期间净投入，得真实收益（basis=fund）；
                // 无交易（迁入建仓等）→ 份额固定，按净值估算（basis=nav）。
                BigDecimal unitNav = navOnOrBefore.get().getUnitNav();
                BigDecimal pastShares = txs.isEmpty() ? shares : sharesOnOrBefore(txs, pastDate);
                BigDecimal netInvest = txs.isEmpty() ? BigDecimal.ZERO : netInvestmentAfter(txs, pastDate);
                pastMV = pastShares.multiply(unitNav).setScale(2, RoundingMode.HALF_UP);
                base = pastMV.add(netInvest);
                change = currentMV.subtract(pastMV).subtract(netInvest);
                basis = txs.isEmpty() ? "nav" : "fund";
            } else if (hasCode) {
                // 期初日无净值（典型：加密价格历史从上线当天才开始积累）。
                // 退而用最早一条记录做近似期初，区间随之缩短，前端标「估算」。
                Optional<FundNavRecord> earliest = fundNavRecordRepository
                        .findTopByFundCodeOrderByNavDateAsc(code);
                if (earliest.isPresent()
                        && earliest.get().getUnitNav() != null
                        && earliest.get().getUnitNav().signum() > 0) {
                    LocalDate effectiveDate = earliest.get().getNavDate();
                    BigDecimal unitNav = earliest.get().getUnitNav();
                    BigDecimal pastShares = txs.isEmpty() ? shares : sharesOnOrBefore(txs, effectiveDate);
                    BigDecimal netInvest = txs.isEmpty() ? BigDecimal.ZERO : netInvestmentAfter(txs, effectiveDate);
                    pastMV = pastShares.multiply(unitNav).setScale(2, RoundingMode.HALF_UP);
                    base = pastMV.add(netInvest);
                    change = currentMV.subtract(pastMV).subtract(netInvest);
                    basis = "nav";
                } else {
                    // 完全没有价格历史：变动记 0，不把本金当收益，也不进百分比分母
                    pastMV = BigDecimal.ZERO;
                    base = BigDecimal.ZERO;
                    change = BigDecimal.ZERO;
                    basis = "manual";
                }
            } else {
                // 无净值无流水的持仓：变动 0
                pastMV = BigDecimal.ZERO;
                base = BigDecimal.ZERO;
                change = BigDecimal.ZERO;
                basis = "manual";
            }

            BigDecimal percent = base.compareTo(BigDecimal.ZERO) > 0
                    ? change.divide(base, 4, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100))
                    : BigDecimal.ZERO;

            if (currentMV.compareTo(BigDecimal.ZERO) > 0 || change.compareTo(BigDecimal.ZERO) != 0) {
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

        // 现金 / 稳定币：不计入变动（2026-12-03 用户口径），也不输出手动汇总行

        BigDecimal totalPercent = totalBase.compareTo(BigDecimal.ZERO) > 0
                ? totalChange.divide(totalBase, 4, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100))
                : BigDecimal.ZERO;

        return ValueChangeDTO.PeriodChange.builder()
                .change(totalChange.setScale(2, RoundingMode.HALF_UP))
                .percent(totalPercent.setScale(2, RoundingMode.HALF_UP))
                .pastValue(totalBase.setScale(2, RoundingMode.HALF_UP))
                .details(details)
                .build();
    }

    /** date 及之前的累计份额（buy/reinvest/bonus_share 加，sell 减）。txs 必须按日期升序 */
    private BigDecimal sharesOnOrBefore(List<Transaction> txs, LocalDate date) {
        BigDecimal shares = BigDecimal.ZERO;
        for (Transaction t : txs) {
            if (t.getDate().isAfter(date)) break;
            shares = shares.add(shareDelta(t));
        }
        return shares;
    }

    /** date 之后的净投入 = 期间买入总额 − 期间卖出总额（分红复投 re-invest 不计入新增本金） */
    private BigDecimal netInvestmentAfter(List<Transaction> txs, LocalDate date) {
        BigDecimal net = BigDecimal.ZERO;
        for (Transaction t : txs) {
            if (!t.getDate().isAfter(date)) continue;
            if (t.getType() == TransactionType.buy) {
                net = net.add(t.getTotal());
            } else if (t.getType() == TransactionType.sell) {
                net = net.subtract(t.getTotal());
            }
        }
        return net;
    }

    private BigDecimal shareDelta(Transaction t) {
        if (t.getType() == TransactionType.sell) {
            return t.getQuantity().negate();
        }
        return t.getQuantity();
    }
}