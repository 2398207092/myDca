package com.fundtracker.model.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DcaPlanVO {
    private String id;
    private String holdingId;
    private String holdingName;
    private String holdingCode;
    private BigDecimal amount;
    private String frequency;
    private Integer day;
    private String tradingMarket;
    /** 扣款账户（可空） */
    private String accountId;
    private String status;
    private BigDecimal totalInvested;
    private BigDecimal totalShares;
    private Integer totalExecutions;
    private LocalDate nextExecutionDate;
    private LocalDateTime lastExecutedAt;
    private LocalDate startedAt;
    private LocalDate endedAt;
    private LocalDateTime createdAt;
    /** 该计划市场的当年节假日数据是否已配置；false 时定投会被暂停 */
    private Boolean calendarReady;
}
