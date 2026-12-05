package com.fundtracker.service;

import com.fundtracker.event.TransactionChangedEvent;
import com.fundtracker.exception.BusinessException;
import com.fundtracker.model.dto.*;
import com.fundtracker.model.entity.DividendEvent;
import com.fundtracker.model.entity.FundDividendRecord;
import com.fundtracker.model.entity.Holding;
import com.fundtracker.model.entity.Transaction;
import com.fundtracker.model.enums.CostAlgorithm;
import com.fundtracker.model.enums.EventStatus;
import com.fundtracker.model.enums.HoldingType;
import com.fundtracker.model.enums.TransactionType;
import com.fundtracker.repository.DcaPlanRepository;
import com.fundtracker.repository.DividendEventRepository;
import com.fundtracker.repository.FundDividendRecordRepository;
import com.fundtracker.repository.HoldingRepository;
import com.fundtracker.repository.HoldingSnapshotRepository;
import com.fundtracker.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class HoldingService {

    private final HoldingRepository holdingRepository;
    private final TransactionRepository transactionRepository;
    private final CostCalculator costCalculator;
    private final FundDividendScrapeService fundDividendScrapeService;
    private final FundNavScrapeService fundNavScrapeService;
    private final FundDividendRecordRepository fundDividendRecordRepository;
    private final DividendEventRepository dividendEventRepository;
    private final DcaPlanRepository dcaPlanRepository;
    private final HoldingSnapshotRepository holdingSnapshotRepository;
    private final ManualAssetService manualAssetService;
    private final com.fundtracker.service.AccountService accountService;
    private final ApplicationEventPublisher eventPublisher;

    public List<HoldingDTO> listHoldings(String userId, String type, String keyword) {
        List<Holding> holdings;
        if (type != null && !type.isEmpty()) {
            holdings = holdingRepository.findByUserIdAndTypeAndDeletedFalse(userId, type);
        } else if (keyword != null && !keyword.isEmpty()) {
            holdings = holdingRepository.findByUserIdAndNameOrCodeContainingAndDeletedFalse(userId, keyword);
        } else {
            holdings = holdingRepository.findByUserIdAndDeletedFalseOrderByMarketValueDesc(userId);
        }
        return holdings.stream().map(this::toDTO).collect(Collectors.toList());
    }

    /**
     * 资产分类兜底：加密币必须归到 crypto。
     * 否则 asset-overview 的 5 个分类都不认它，该持仓在总资产里一分钱都不算。
     * 其他类型保持用户传入值（null = 未分类）。
     */
    private String resolveAssetCategory(CreateHoldingReq req) {
        String category = req.getAssetCategory();
        if (category != null && !category.isBlank()) {
            return category;
        }
        return "crypto".equalsIgnoreCase(req.getType()) ? "crypto" : null;
    }

    /**
     * 账户归属：校验资产类型与账户本位币匹配（USDT 账户只能挂加密资产，CNY 账户不能）。
     * P1-29 修复：同时校验账户归属于当前用户，防止挂到他人账户。
     * 不传 accountId 视为未归属，允许（历史持仓都没有账户）。
     */
    private String resolveAccountId(CreateHoldingReq req, String userId) {
        String accountId = req.getAccountId();
        if (accountId == null || accountId.isBlank()) {
            // 资产必须归属账户：不关联会让现金账与资产账脱节（失真）
            throw BusinessException.invalidParam("请选择归属账户");
        }
        boolean isCrypto = "crypto".equalsIgnoreCase(req.getType());
        if (!accountService.matchesAssetTypeForUser(userId, accountId, isCrypto)) {
            throw BusinessException.invalidParam(isCrypto
                    ? "加密资产只能挂在 USDT 本位币的账户（如交易所账户）下"
                    : "人民币资产不能挂在 USDT 本位币的账户（交易所）下");
        }
        return accountId;
    }

    public HoldingDTO getHolding(String id, String userId) {
        Holding holding = holdingRepository.findByIdAndUserIdAndDeletedFalse(id, userId)
                .orElseThrow(BusinessException::holdingNotFound);
        
        // 对于基金/ETF类型，增量更新净值到数据库
        if (holding.getType() == HoldingType.fund || holding.getType() == HoldingType.ETF) {
            refreshMarketValue(holding);
        }
        
        // 计算预测年分红（基于基金历史分红记录）
        calculatePredictedDividend(holding);
        
        // 计算累计已获分红（基于已到账分红事件）
        calculateTotalDividendReceived(holding);
        
        // 重新计算衍生指标（成本息率、回本进度等），skipCostRecalc=true 避免覆盖用户手动设置的成本
        recalculateHoldingMetrics(holding, true);
        
        holding = holdingRepository.save(holding);
        
        return toDTO(holding);
    }
    
    /**
     * 刷新持仓市值（本地优先）：直接读 fund_nav_records 最新净值，不调外部 API。
     * 供查看持仓（getHolding）与交易链路使用，符合"净值只在每日定时喂表"的约定。
     */
    private void refreshMarketValue(Holding holding) {
        FundNavScrapeService.LatestNavResult result = fundNavScrapeService.getLatestNavFromDb(holding.getCode());
        applyLatestNav(holding, result);
    }

    /**
     * 定时任务入口：抓取并保存最新净值到 fund_nav_records（外部 API 只在此时调用），
     * 随后用本地最新净值刷新市值/价格。
     */
    private void fetchAndRefreshMarketValue(Holding holding) {
        // 外部 API 抓取最新一条并写入 fund_nav_records
        try {
            fundNavScrapeService.incrementalUpdate(holding.getCode());
        } catch (Exception e) {
            log.warn("定时抓取基金 {} 净值失败: {}", holding.getCode(), e.getMessage());
        }
        // 用本地最新净值刷新市值
        FundNavScrapeService.LatestNavResult result = fundNavScrapeService.getLatestNavFromDb(holding.getCode());
        applyLatestNav(holding, result);
    }

    /** 将最新净值应用到持仓的市值/价格字段（仅当净值日期更新时刷新，避免回退） */
    private void applyLatestNav(Holding holding, FundNavScrapeService.LatestNavResult result) {
        if (result != null && result.unitNav() != null) {
            BigDecimal latestPrice = result.unitNav();
            LocalDate priceDate = result.navDate();

            // 只在净值日期更新时才刷新
            LocalDate currentPriceDate = holding.getPriceDate();
            if (currentPriceDate == null || priceDate.isAfter(currentPriceDate)) {
                holding.setLatestPrice(latestPrice);
                holding.setPriceDate(priceDate);

                // 计算新的市值 = 份额 × 最新净值
                BigDecimal newMarketValue = holding.getShares()
                        .multiply(latestPrice)
                        .setScale(2, RoundingMode.HALF_UP);
                holding.setMarketValue(newMarketValue);

                holdingRepository.save(holding);
                log.info("刷新持仓 {}({}) 市值成功: ¥{}", holding.getName(), holding.getCode(), newMarketValue);
            }
        } else {
            log.warn("刷新持仓 {}({}) 市值失败: 未获取到净值数据", holding.getName(), holding.getCode());
        }
    }

    @Transactional
    public HoldingDTO createHolding(String userId, CreateHoldingReq req) {
        // 检查当前用户是否已添加该代码
        if (holdingRepository.existsByCodeAndUserIdAndDeletedFalse(req.getCode(), userId)) {
            throw BusinessException.holdingCodeExists();
        }

        CostAlgorithm algorithm = req.getCostAlgorithm() != null ?
                CostAlgorithm.valueOf(req.getCostAlgorithm()) : CostAlgorithm.diluted;

        BigDecimal buyFeeRate = req.getBuyFeeRate() != null ? req.getBuyFeeRate() : new BigDecimal("0.15");
        BigDecimal sellFeeRate = req.getSellFeeRate() != null ? req.getSellFeeRate() : BigDecimal.ZERO;

        BigDecimal shares = req.getShares();
        BigDecimal costPerShare = req.getCost();  // 用户输入的是每份成本

        // 总成本 = 份额 × 每份成本
        BigDecimal totalCost = shares.multiply(costPerShare).setScale(2, RoundingMode.HALF_UP);

        // 初始市值 = 总成本（创建时假设市值等于成本）
        BigDecimal marketValue = totalCost;

        // 生成随机颜色
        String[] colors = {"#FF7A45", "#4CAF50", "#2196F3", "#9C27B0", "#FF9800", "#E91E63", "#00BCD4"};
        String color = colors[(int)(Math.random() * colors.length)];

        // 不要手动设置 ID：@Id 为 @GeneratedValue，手动赋值 + @Version 为 null 会被
        // Hibernate 6 判为游离实体并抛异常（新建持仓直接 500）。id 由 save() 后回填，
        // 后续 Transaction/现金联动均在 save 之后引用 holding.getId()，顺序安全。
        Holding holding = Holding.builder()
                .name(req.getName())
                .code(req.getCode())
                .type(HoldingType.valueOf(req.getType()))
                .costAlgorithm(algorithm)
                .shares(shares)
                .costPerShare(costPerShare)
                .cost(totalCost)
                .marketValue(marketValue)
                .quoteCurrency(req.getQuoteCurrency() != null && !req.getQuoteCurrency().isBlank()
                        ? req.getQuoteCurrency().toUpperCase() : "CNY")
                .costEstimated(Boolean.TRUE.equals(req.getCostEstimated()))
                .predictedDividend(BigDecimal.ZERO)
                .dividendRate(BigDecimal.ZERO)
                .priceDividendRate(BigDecimal.ZERO)
                .totalDividendReceived(BigDecimal.ZERO)
                .netInvestment(totalCost)
                .dividendRecoveryRate(BigDecimal.ZERO)
                .estimatedRecoveryYears(BigDecimal.ZERO)
                .reinvestRecoveryYears(BigDecimal.ZERO)
                .color(color)
                .assetCategory(resolveAssetCategory(req))
                .accountId(resolveAccountId(req, userId))
                .buyFeeRate(buyFeeRate)
                .sellFeeRate(sellFeeRate)
                .userId(userId)
                .deleted(false)
                .build();

        holding = holdingRepository.save(holding);

        // 加密币：价格由 CryptoPriceService 维护，不走基金的分红/净值/初始买入交易链路。
        // 否则会给 BTC 抓天天基金、并凭空生成一笔带手续费的买入交易（成本会被抬高 0.15%）。
        if (holding.getType() == HoldingType.crypto) {
            log.info("创建加密币持仓 {}：{} {}，成本估算={}，跳过基金抓取与初始交易",
                    holding.getName(), holding.getShares(), holding.getCode(), holding.isCostEstimated());
            return toDTO(holding);
        }

        // 创建持仓后触发分红数据抓取
        try {
            fundDividendScrapeService.scrapeAndSave(holding.getCode());
        } catch (Exception e) {
            log.warn("创建持仓后抓取分红数据失败: {}", e.getMessage());
        }

        // 创建持仓后触发净值数据抓取（最近5年）
        try {
            fundNavScrapeService.fetchIfEmpty(holding.getCode());
        } catch (Exception e) {
            log.warn("创建持仓后抓取净值数据失败: {}", e.getMessage());
        }

        // 创建初始买入交易记录（含现金扣减）
        // V-003 修复：不再 catch 吞异常——初始交易或扣现金失败时让异常传播，
        // @Transactional 整体回滚（持仓+交易+现金原子），杜绝「持仓入账而现金未扣」的账实脱节
        BigDecimal price = costPerShare; // 买入单价 = 每份成本
        BigDecimal principal = shares.multiply(price).setScale(2, RoundingMode.HALF_UP);
        // 按持仓买入费率计算手续费：fee = 本金 × 费率%
        BigDecimal feeRate = buyFeeRate != null ? buyFeeRate : new BigDecimal("0.15");
        BigDecimal fee = principal.multiply(feeRate)
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        BigDecimal total = principal.add(fee).setScale(2, RoundingMode.HALF_UP);
        Transaction initTx = Transaction.builder()
                .id(UUID.randomUUID().toString())
                .holdingId(holding.getId())
                .userId(userId)
                .type(TransactionType.buy)
                .date(LocalDate.now())
                .quantity(shares)
                .price(price)
                .fee(fee)
                .total(total)
                .source("manual")
                .build();
        transactionRepository.save(initTx);
        log.info("为持仓 {} 创建初始买入交易: {}份 @ ¥{}, 手续费={}, 总额={}",
                holding.getName(), shares, price, fee, total);

        // 扣减现金（买入交易，含手续费）；账户无现金资产时 adjustCash 抛错 → 整体回滚
        manualAssetService.adjustCash(holding.getId(), total.negate(), userId);

        // 初始交易后刷新净值（非关键路径，异常仅记日志）
        // 本地优先：仅当本地无该基金任何净值时才触发外部抓取（冷启动兜底），避免每笔交易打外部 API
        try {
            FundNavScrapeService.LatestNavResult navResult = fundNavScrapeService.getLatestNavFromDb(holding.getCode());
            if (navResult == null) {
                navResult = fundNavScrapeService.incrementalUpdate(holding.getCode());
            }
            if (navResult != null && navResult.unitNav() != null) {
                BigDecimal newMarketValue = holding.getShares()
                        .multiply(navResult.unitNav())
                        .setScale(2, RoundingMode.HALF_UP);
                holding.setMarketValue(newMarketValue);
                holding.setLatestPrice(navResult.unitNav());
                holding.setPriceDate(navResult.navDate());
                log.info("创建持仓后刷新 {} 市值: ¥{}", holding.getName(), newMarketValue);
            }
        } catch (Exception e) {
            log.warn("创建持仓后刷新净值失败: {}", e.getMessage());
        }

        // 交易变更后发布事件触发分红事件同步
        eventPublisher.publishEvent(new TransactionChangedEvent(holding.getId(), userId));

        // 根据抓取的分红数据计算预测年分红
        calculatePredictedDividend(holding);

        // 重新计算所有指标（成本息率、市值息率、回本进度等）
        // P1-24 修复：迁入持仓（costEstimated=true）必须跳过成本重算——
        // 上面的伪造初始买入交易会把用户手输成本覆盖成 price×(1+费率%)
        recalculateHoldingMetrics(holding, holding.isCostEstimated());

        holding = holdingRepository.save(holding);

        return toDTO(holding);
    }

    @Transactional
    public HoldingDTO updateHolding(String id, UpdateHoldingReq req, String userId) {
        Holding holding = holdingRepository.findByIdAndUserIdAndDeletedFalse(id, userId)
                .orElseThrow(BusinessException::holdingNotFound);

        boolean sharesOrCostChanged = false;

        if (req.getName() != null) holding.setName(req.getName());
        if (req.getCostAlgorithm() != null) {
            holding.setCostAlgorithm(CostAlgorithm.valueOf(req.getCostAlgorithm()));
        }
        if (req.getShares() != null) {
            holding.setShares(req.getShares());
            sharesOrCostChanged = true;
            // 份额变了，联动更新市值 = 份额 × 最新净值（如果有的话）
            updateMarketValueFromLatestPrice(holding);
        }
        if (req.getCostPerShare() != null) {
            holding.setCostPerShare(req.getCostPerShare());
            sharesOrCostChanged = true;
            // 总成本 = 份额 × 每份成本
            BigDecimal totalCost = holding.getShares()
                    .multiply(req.getCostPerShare())
                    .setScale(2, RoundingMode.HALF_UP);
            holding.setCost(totalCost);
        }
        if (req.getAssetCategory() != null) holding.setAssetCategory(req.getAssetCategory());
        if (req.getBuyFeeRate() != null) holding.setBuyFeeRate(req.getBuyFeeRate());
        if (req.getSellFeeRate() != null) holding.setSellFeeRate(req.getSellFeeRate());

        // 归属账户：空串 = 清除归属；非空 = 校验本位币匹配后设置
        if (req.getAccountId() != null) {
            String newAccountId = req.getAccountId().isBlank() ? null : req.getAccountId();
            if (newAccountId == null) {
                throw BusinessException.invalidParam("资产必须归属账户，不能清除");
            }
            {
                boolean isCrypto = holding.getType() == HoldingType.crypto;
                if (!accountService.matchesAssetTypeForUser(userId, newAccountId, isCrypto)) {
                    throw BusinessException.invalidParam(isCrypto
                            ? "加密资产只能挂在 USDT 本位币的账户（如交易所账户）下"
                            : "人民币资产不能挂在 USDT 本位币的账户（交易所）下");
                }
            }
            holding.setAccountId(newAccountId);
        }

        // 如果份额或每份成本被手动改了，跳过交易记录推算的成本，直接用用户输入值
        // 只重算衍生指标（息率、回本年限等）
        // 迁入持仓必须跳过成本重算（否则只改名/费率就抹掉手工成本）
        recalculateHoldingMetrics(holding, sharesOrCostChanged || holding.isCostEstimated());

        holding = holdingRepository.save(holding);
        return toDTO(holding);
    }

    /**
     * 用最新净值 × 份额 更新市值；如果没有最新净值，用每份成本兜底
     */
    private void updateMarketValueFromLatestPrice(Holding holding) {
        BigDecimal price = holding.getLatestPrice();
        if (price != null && price.compareTo(BigDecimal.ZERO) > 0) {
            holding.setMarketValue(holding.getShares()
                    .multiply(price)
                    .setScale(2, RoundingMode.HALF_UP));
        } else if (holding.getCostPerShare() != null && holding.getCostPerShare().compareTo(BigDecimal.ZERO) > 0) {
            holding.setMarketValue(holding.getShares()
                    .multiply(holding.getCostPerShare())
                    .setScale(2, RoundingMode.HALF_UP));
        }
    }

    /** 现金联动上线日：此前的交易处于「纯记账」时代未扣过现金，删除时不回补（宁少回补不虚增现金）。局限：补录旧日期的交易不会被回补。 */
    private static final LocalDate CASH_LINK_SINCE = LocalDate.of(2026, 10, 28);

    @Transactional
    public void deleteHolding(String userId, String id) {
        Holding holding = holdingRepository.findByIdAndUserIdAndDeletedFalse(id, userId)
                .orElseThrow(BusinessException::holdingNotFound);

        // P0-5 修复：删除持仓前，把「现金联动上线后」该持仓真实流出的现金净额加回账户。
        // 口径与 createTransaction 的现金联动严格互逆：buy 扣 total（含手续费）、sell 到账 = qty×price − fee；
        // reinvest / bonus_share / crypto 本就不联动现金，天然排除。
        if (holding.getType() != HoldingType.crypto) {
            BigDecimal netOutflow = BigDecimal.ZERO;
            for (Transaction tx : transactionRepository.findByHoldingId(id)) {
                if (tx.getDate() == null || tx.getDate().isBefore(CASH_LINK_SINCE)) continue;
                if (tx.getType() == TransactionType.buy) {
                    netOutflow = netOutflow.add(tx.getTotal());
                } else if (tx.getType() == TransactionType.sell) {
                    netOutflow = netOutflow.subtract(tx.getQuantity().multiply(tx.getPrice())
                            .subtract(tx.getFee()).setScale(2, RoundingMode.HALF_UP));
                }
            }
            if (netOutflow.signum() > 0) {
                try {
                    manualAssetService.adjustCash(holding.getId(), holding.getAccountId(), netOutflow, userId);
                    log.info("删除持仓 {}：回补现金 ¥{}（现金联动上线后的净流出）", holding.getName(), netOutflow);
                } catch (BusinessException e) {
                    // 删除是清理动作，不被「无现金可回补」阻塞；明确记录留痕
                    log.warn("删除持仓 {}：现金回补跳过——{}", holding.getName(), e.getMessage());
                }
            }
        }

        // 物理级联删除：交易 → 分红事件 → 定投计划 → 快照 → 持仓
        int txCount = transactionRepository.deleteByHoldingId(id);
        int evCount = dividendEventRepository.deleteByHoldingId(id);
        int dcaCount = dcaPlanRepository.deleteByHoldingId(id);
        int snapCount = holdingSnapshotRepository.deleteByHoldingId(id);
        holdingRepository.delete(holding);

        log.info("已删除持仓 {} (ID: {})，连带删除 {} 条交易记录、{} 条分红事件、{} 条定投计划、{} 条快照",
                holding.getName(), id, txCount, evCount, dcaCount, snapCount);
    }

    public void recalculateHoldingMetrics(Holding holding) {
        recalculateHoldingMetrics(holding, false);
    }

    /**
     * 重新计算持仓指标
     * @param skipCostRecalc 是否跳过从交易记录推算成本（编辑持仓手动设置了份额/每份成本时为 true）
     */
    public void recalculateHoldingMetrics(Holding holding, boolean skipCostRecalc) {
        // 获取该持仓的所有交易
        List<Transaction> transactions = transactionRepository.findByHoldingId(holding.getId());

        BigDecimal totalBuy = BigDecimal.ZERO;
        BigDecimal totalSell = BigDecimal.ZERO;
        BigDecimal totalBuyShares = BigDecimal.ZERO;

        for (Transaction tx : transactions) {
            switch (tx.getType()) {
                case buy:
                    totalBuy = totalBuy.add(tx.getTotal());
                    totalBuyShares = totalBuyShares.add(tx.getQuantity());
                    break;
                case sell:
                    totalSell = totalSell.add(tx.getTotal());
                    break;
                case reinvest:
                    totalBuy = totalBuy.add(tx.getTotal());
                    totalBuyShares = totalBuyShares.add(tx.getQuantity());
                    break;
                case bonus_share:
                    // 送股不增加成本
                    totalBuyShares = totalBuyShares.add(tx.getQuantity());
                    break;
            }
        }

        BigDecimal totalDividend = holding.getTotalDividendReceived();
        BigDecimal currentShares = holding.getShares();

        BigDecimal costPerShare;
        BigDecimal netInvestment;
        BigDecimal totalCost;

        if (skipCostRecalc) {
            // 编辑持仓模式：保持用户手动设置的每份成本和总成本，不覆盖
            costPerShare = holding.getCostPerShare() != null ?
                    holding.getCostPerShare() : BigDecimal.ZERO;
            totalCost = holding.getCost() != null ?
                    holding.getCost() : BigDecimal.ZERO;
            // 净投入：迁入持仓（costEstimated=1）必须跟随成本——迁入成本就是用户真实投入的钱。
            // 否则会被交易汇总覆盖：BTC 6,186.81 在首笔定投后变成 46.84，收益率虚高 +13,102%（2026-10-29 事故）
            netInvestment = holding.isCostEstimated()
                    ? totalCost
                    : costCalculator.calculateNetInvestment(
                            holding.getCostAlgorithm(),
                            totalBuy, totalSell, totalDividend);
            if (!holding.isCostEstimated()
                    && netInvestment.compareTo(BigDecimal.ZERO) == 0 && totalBuy.compareTo(BigDecimal.ZERO) == 0) {
                netInvestment = holding.getCost();
            }
            // 同步写入 netInvestment，避免后续查询时被覆盖
            holding.setNetInvestment(netInvestment);
        } else {
            // 交易模式：从交易记录重新计算一切。
            // 例外：从外部迁入的持仓（如冷钱包转入的 BTC）没有任何买入交易，
            // 若仍按交易推算，costPerShare 会被算成 0，详情页就会错误显示「成本已收回」。
            boolean noBuyHistory = totalBuyShares.compareTo(BigDecimal.ZERO) == 0
                    && holding.getCostPerShare() != null
                    && holding.getCostPerShare().compareTo(BigDecimal.ZERO) > 0;

            if (noBuyHistory) {
                costPerShare = holding.getCostPerShare();
                totalCost = holding.getCost() != null && holding.getCost().compareTo(BigDecimal.ZERO) > 0
                        ? holding.getCost()
                        : costPerShare.multiply(currentShares).setScale(2, RoundingMode.HALF_UP);
                netInvestment = totalCost;
            } else {
                costPerShare = costCalculator.calculateCostPerShare(
                        holding.getCostAlgorithm(),
                        totalBuy, totalSell, totalDividend,
                        totalBuyShares, currentShares
                );

                netInvestment = costCalculator.calculateNetInvestment(
                        holding.getCostAlgorithm(),
                        totalBuy, totalSell, totalDividend
                );

                totalCost = costCalculator.calculateTotalCost(costPerShare, currentShares);

                // 如果没有交易，初始净投入 = 创建时的成本
                if (netInvestment.compareTo(BigDecimal.ZERO) == 0 && totalBuy.compareTo(BigDecimal.ZERO) == 0) {
                    netInvestment = holding.getCost();
                    totalCost = holding.getCost();
                }
            }

            holding.setCostPerShare(costPerShare);
            holding.setCost(totalCost);
            holding.setNetInvestment(netInvestment);
        }

        // 计算预测每股分红（基于预测年分红 / 份额）
        BigDecimal predictedDividendPerShare = BigDecimal.ZERO;
        if (currentShares.compareTo(BigDecimal.ZERO) > 0) {
            predictedDividendPerShare = holding.getPredictedDividend()
                    .divide(currentShares, 4, RoundingMode.HALF_UP);
        }

        // 计算成本息率
        BigDecimal dividendRate = costCalculator.calculateDividendRate(
                predictedDividendPerShare, costPerShare
        );

        // 计算股价息率（用最新净值）
        BigDecimal latestPrice = holding.getLatestPrice() != null ?
                holding.getLatestPrice() : BigDecimal.ZERO;
        BigDecimal priceDividendRate = costCalculator.calculatePriceDividendRate(
                predictedDividendPerShare, latestPrice
        );

        // 计算回本进度
        BigDecimal recoveryRate = costCalculator.calculateRecoveryRate(
                totalDividend, netInvestment
        );

        // 计算预计回本年限
        BigDecimal recoveryYears = costCalculator.calculateRecoveryYears(
                netInvestment, totalDividend, holding.getPredictedDividend()
        );

        // 计算复投回本年限（用实体中存储的最新净值）
        BigDecimal reinvestYears = costCalculator.calculateReinvestRecoveryYears(
                netInvestment, totalDividend, holding.getPredictedDividend(),
                currentShares, latestPrice
        );

        // 更新持仓指标
        holding.setDividendRate(dividendRate);
        holding.setPriceDividendRate(priceDividendRate);
        holding.setDividendRecoveryRate(recoveryRate);
        holding.setEstimatedRecoveryYears(recoveryYears);
        holding.setReinvestRecoveryYears(reinvestYears);

        // 一致性自检：手动 costPerShare 与交易推算值的偏差
        if (skipCostRecalc && totalBuyShares.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal txAvgCost = totalBuy.divide(totalBuyShares, 4, RoundingMode.HALF_UP);
            if (costPerShare.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal ratio = costPerShare.divide(txAvgCost, 2, RoundingMode.HALF_UP);
                if (ratio.compareTo(new BigDecimal("0.1")) < 0
                        || ratio.compareTo(new BigDecimal("10")) > 0) {
                    log.warn("⚠️ 成本异常 [{}] 手动设置每份成本={} vs 交易加权均价={}，偏差={}倍",
                            holding.getName(), costPerShare, txAvgCost, ratio);
                }
            }
        }
    }

    /**
     * 计算预测年分红：基于基金历史分红记录，通过频率识别计算年均每份分红，再乘以持有份额
     */
    public void calculatePredictedDividend(Holding holding) {
        // 仅对基金/ETF类型计算分红
        if (holding.getType() != HoldingType.fund && holding.getType() != HoldingType.ETF) {
            holding.setPredictedDividend(BigDecimal.ZERO);
            return;
        }

        String fundCode = holding.getCode();
        List<FundDividendRecord> allRecords = fundDividendRecordRepository.findByFundCodeOrderByExDateDesc(fundCode);

        // 只取近 3 年的记录，排除异常旧数据
        LocalDate cutoff = LocalDate.now().minusYears(3);
        List<FundDividendRecord> records = allRecords.stream()
                .filter(r -> r.getExDate() != null && !r.getExDate().isBefore(cutoff))
                .collect(Collectors.toList());

        if (records.isEmpty() && !allRecords.isEmpty()) {
            // 如果近3年没记录但总记录不为空，可能是数据太久远，用全部记录
            records = allRecords;
        }

        if (records.isEmpty()) {
            // 没有分红记录，尝试抓取
            try {
                log.info("{} 无本地分红记录，触发抓取", fundCode);
                fundDividendScrapeService.scrapeAndSave(fundCode);
                records = fundDividendRecordRepository.findByFundCodeOrderByExDateDesc(fundCode);
            } catch (Exception e) {
                log.warn("抓取 {} 分红数据失败: {}", fundCode, e.getMessage());
            }
        }

        if (!records.isEmpty()) {
            DividendInfoDTO info = fundDividendScrapeService.calculateWithFrequency(records, holding.getType().name());
            if (info != null && info.getAnnualDividendPerShare() != null
                    && info.getAnnualDividendPerShare().compareTo(BigDecimal.ZERO) > 0) {
                // 预测总分红 = 每份年分红 × 份额
                BigDecimal totalPredicted = info.getAnnualDividendPerShare()
                        .multiply(holding.getShares())
                        .setScale(2, RoundingMode.HALF_UP);
                holding.setPredictedDividend(totalPredicted);
                log.info("计算 {} 预测年分红: {}元 (每份年分红: {}, 频率: {}, 份额: {})",
                        holding.getName(), totalPredicted, info.getAnnualDividendPerShare(),
                        info.getDividendFrequencyDesc(), holding.getShares());
                return;
            }
        }

        // 无分红数据
        holding.setPredictedDividend(BigDecimal.ZERO);
    }

    /**
     * 计算累计已获分红：汇总该持仓所有已到账分红事件的金额
     */
    private void calculateTotalDividendReceived(Holding holding) {
        List<DividendEvent> distributedEvents = dividendEventRepository
                .findByHoldingIdAndStatus(holding.getId(), EventStatus.distributed);

        BigDecimal total = distributedEvents.stream()
                .map(DividendEvent::getAmount)
                .filter(amount -> amount != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        if (total.compareTo(BigDecimal.ZERO) > 0) {
            holding.setTotalDividendReceived(total);
            log.info("计算 {} 累计已获分红: {}元 (来自{}条分红事件)",
                    holding.getName(), total, distributedEvents.size());
        } else {
            // 如果分红事件为空，保持0
            holding.setTotalDividendReceived(BigDecimal.ZERO);
        }
    }

    @Transactional
    public HoldingDTO updateHoldingCategory(String userId, String id, UpdateHoldingCategoryReq req) {
        Holding holding = holdingRepository.findByIdAndUserIdAndDeletedFalse(id, userId)
                .orElseThrow(BusinessException::holdingNotFound);
        holding.setAssetCategory(req.getAssetCategory());
        holding = holdingRepository.save(holding);
        log.info("更新持仓 {} 分类为: {}", holding.getName(), req.getAssetCategory());
        return toDTO(holding);
    }

    @Transactional
    public HoldingDTO updateDividendReinvest(String userId, String id, UpdateDividendReinvestReq req) {
        Holding holding = holdingRepository.findByIdAndUserIdAndDeletedFalse(id, userId)
                .orElseThrow(BusinessException::holdingNotFound);
        holding.setDividendReinvest(req.getDividendReinvest());
        holding = holdingRepository.save(holding);
        log.info("更新持仓 {} 分红复投: {}", holding.getName(), req.getDividendReinvest());
        return toDTO(holding);
    }

    /**
     * 全量刷新所有持仓：抓取最新净值 → 重算市值 → 重算分红预测 → 重算已收分红 → 重算所有指标
     * 供定时任务（FundNavScheduler、FundDividendScheduler）调用，串行执行避免风控
     */
    public void refreshAllHoldings() {
        List<Holding> holdings = holdingRepository.findByDeletedFalseOrderByMarketValueDesc();
        if (holdings.isEmpty()) {
            log.info("无持仓，跳过全量刷新");
            return;
        }
        log.info("开始全量刷新 {} 个持仓的净值和指标", holdings.size());
        int success = 0;
        for (Holding holding : holdings) {
            try {
                refreshSingleHoldingInternal(holding);
                success++;
                // 持仓间短暂间隔，避免被东财风控
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.error("刷新持仓 {}({}) 失败: {}", holding.getName(), holding.getCode(), e.getMessage());
            }
        }
        log.info("全量刷新完成: 成功 {}/{}", success, holdings.size());
    }

    /**
     * 仅重算分红相关指标（预测分红 / 已收分红 / 衍生指标），<b>不抓净值</b>。
     * 供 FundDividendScheduler 使用：分红记录变化不影响净值，无需再打一轮外部 API。
     * <p>
     * 2026-11-10 性能优化：此前分红刷新后会调 {@link #refreshAllHoldings()}，
     * 把每只持仓的净值重抓一遍（N 只持仓 = N 次 HTTP + N×500ms sleep），
     * 与分红毫无关系，占「点更新等半分钟」的大头。
     */
    public void refreshAllDividendMetrics() {
        List<Holding> holdings = holdingRepository.findByDeletedFalseOrderByMarketValueDesc();
        if (holdings.isEmpty()) {
            log.info("无持仓，跳过分红指标重算");
            return;
        }
        int success = 0;
        for (Holding holding : holdings) {
            try {
                calculatePredictedDividend(holding);
                calculateTotalDividendReceived(holding);
                recalculateHoldingMetrics(holding, holding.isCostEstimated());
                holdingRepository.save(holding);
                success++;
            } catch (Exception e) {
                log.error("重算持仓 {}({}) 分红指标失败: {}", holding.getName(), holding.getCode(), e.getMessage());
            }
        }
        log.info("分红指标重算完成: 成功 {}/{}", success, holdings.size());
    }

    /**
     * 刷新单个持仓：抓取最新净值 → 重算市值 → 重算分红预测 → 重算已收分红 → 重算所有指标
     * 供 DcaScheduler 在定投执行后调用
     */
    public void refreshSingleHolding(String holdingId) {
        Holding holding = holdingRepository.findByIdAndDeletedFalse(holdingId)
                .orElseThrow(() -> new RuntimeException("持仓不存在: " + holdingId));
        refreshSingleHoldingInternal(holding);
    }

    /**
     * 内部刷新逻辑：净值刷新 → 分红预测 → 已收分红 → 指标重算 → 持久化
     */
    private void refreshSingleHoldingInternal(Holding holding) {
        // 仅对基金/ETF 类型刷新净值
        if (holding.getType() == HoldingType.fund || holding.getType() == HoldingType.ETF) {
            // 定时任务入口：显式抓取最新净值并写入 fund_nav_records（每日喂表，
            // 外部 API 只在定时刷新时调用；本次抓取结果同样更新市值/价格）
            fetchAndRefreshMarketValue(holding);
        }
        calculatePredictedDividend(holding);
        calculateTotalDividendReceived(holding);
        // 迁入持仓（成本手工录入）必须跳过从交易推算成本——否则夜间净值刷新任务会把
        // 迁入成本覆盖成「只有交易那部分」（2026-10-29 本地 BTC 成本被重算成 46.84 的现场；
        // 生产 11/02 首次定投后当晚 22:00 就会踩）
        recalculateHoldingMetrics(holding, holding.isCostEstimated());
        holdingRepository.save(holding);
        log.info("刷新持仓 {}({}) 完成: 市值={}, 预测分红={}, 已收分红={}",
                holding.getName(), holding.getCode(),
                holding.getMarketValue(), holding.getPredictedDividend(),
                holding.getTotalDividendReceived());
    }

    private HoldingDTO toDTO(Holding holding) {        // 市值 = 份额 × 最新净值（计算值，不读缓存）
        BigDecimal marketValue;
        if (holding.getLatestPrice() != null && holding.getLatestPrice().compareTo(BigDecimal.ZERO) > 0) {
            marketValue = holding.getShares()
                    .multiply(holding.getLatestPrice())
                    .setScale(2, RoundingMode.HALF_UP);
        } else {
            // 无净值时用成本兜底
            marketValue = holding.getCost() != null ? holding.getCost() : BigDecimal.ZERO;
        }

        return HoldingDTO.builder()
                .id(holding.getId())
                .name(holding.getName())
                .code(holding.getCode())
                .type(holding.getType().name())
                .costAlgorithm(holding.getCostAlgorithm().name())
                .shares(holding.getShares())
                .costPerShare(holding.getCostPerShare())
                .cost(holding.getCost())
                .marketValue(marketValue)
                .latestPrice(holding.getLatestPrice())
                .priceDate(holding.getPriceDate())
                .quoteCurrency(holding.getQuoteCurrency())
                .accountId(holding.getAccountId())
                .quotePrice(holding.getQuotePrice())
                .costEstimated(holding.isCostEstimated())
                .priceSource(holding.getPriceSource())
                .priceUpdatedAt(holding.getPriceUpdatedAt())
                .predictedDividend(holding.getPredictedDividend())
                .dividendRate(holding.getDividendRate())
                .priceDividendRate(holding.getPriceDividendRate())
                .totalDividendReceived(holding.getTotalDividendReceived())
                .netInvestment(holding.getNetInvestment())
                .costUsdt(holding.getCostUsdt())
                .netInvestmentUsdt(holding.getNetInvestmentUsdt())
                .dividendRecoveryRate(holding.getDividendRecoveryRate())
                .estimatedRecoveryYears(holding.getEstimatedRecoveryYears())
                .reinvestRecoveryYears(holding.getReinvestRecoveryYears())
                .color(holding.getColor())
                .assetCategory(holding.getAssetCategory())
                .dividendReinvest(holding.getDividendReinvest())
                .buyFeeRate(holding.getBuyFeeRate())
                .sellFeeRate(holding.getSellFeeRate())
                .build();
    }
}
