package com.fundtracker.model.entity;

import com.fundtracker.model.enums.TransactionType;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.math.BigDecimal;
import java.time.LocalDate;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "transactions", indexes = {
    @Index(name = "idx_transactions_holding_id", columnList = "holdingId")
})
public class Transaction {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    /** 数据归属用户 ID */
    @Column(length = 36)
    private String userId;

    @Column(nullable = false)
    private String holdingId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TransactionType type;

    @Column(nullable = false)
    private LocalDate date;

    // 精度 24,8：BTC 定投单笔份额约 0.000086 枚，18,4 会截成 0.0001（多买 13.7%，2026-10-28 事故）
    @Column(nullable = false, precision = 24, scale = 8)
    private BigDecimal quantity;

    @Column(nullable = false, precision = 24, scale = 8)
    private BigDecimal price;

    @Column(nullable = false, precision = 18, scale = 2)
    private BigDecimal fee;

    @Column(nullable = false, precision = 18, scale = 2)
    private BigDecimal total;

    /**
     * 原始报价单价（USDT/枚）。加密币交易才会填；基金为空。
     * 与 price 的关系：price（人民币）= quotePrice × exchangeRate，汇率锁死在成交日。
     */
    @Column(name = "quote_price", precision = 24, scale = 8)
    private BigDecimal quotePrice;

    /** 原始报价金额（USDT）。加密币交易才会填 */
    @Column(name = "quote_total", precision = 18, scale = 2)
    private BigDecimal quoteTotal;

    /** 原始报价手续费（USDT） */
    @Column(name = "quote_fee", precision = 18, scale = 2)
    private BigDecimal quoteFee;

    /** 成交日 USD/CNY 汇率，锁定后不随行情重算 */
    @Column(name = "exchange_rate", precision = 10, scale = 4)
    private BigDecimal exchangeRate;

    @Column(nullable = false, length = 30)
    private String source;  // "manual" / "dca" / "dividend_reinvest"

    @Column(length = 36)
    private String dcaPlanId;  // nullable, FK to dca_plans
}
