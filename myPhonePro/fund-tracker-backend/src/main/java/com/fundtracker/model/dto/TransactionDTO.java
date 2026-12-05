package com.fundtracker.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.math.BigDecimal;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TransactionDTO {
    private String id;
    private String holdingId;
    private String type;
    private String date;
    private BigDecimal quantity;
    private BigDecimal price;
    private BigDecimal fee;
    private BigDecimal total;
    /** 原始报价（USDT）单价 / 金额 / 手续费；加密币交易才有值 */
    private BigDecimal quotePrice;
    private BigDecimal quoteTotal;
    private BigDecimal quoteFee;
    /** 成交日 USD/CNY 汇率 */
    private BigDecimal exchangeRate;
    private String source;
    private String dcaPlanId;
}
