package com.fundtracker.model.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 节假日日历（2026-12-06）。
 *
 * 数据来源：外部接口每月同步一次，程序运行时只读本表，不直接调接口。
 * market：china（中国法定节假日）/ us（美股休市日）。
 * QDII 不单独存——它由中国/美国两套日历组合判断。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "holiday_calendar",
        uniqueConstraints = @UniqueConstraint(name = "uk_holiday_market_date", columnNames = {"market", "holiday_date"}),
        indexes = @Index(name = "idx_holiday_market", columnList = "market"))
public class HolidayCalendar {

    @Id
    @Column(length = 36)
    private String id;

    /** china / us */
    @Column(nullable = false, length = 10)
    private String market;

    @Column(name = "holiday_date", nullable = false)
    private LocalDate holidayDate;

    @Column(length = 50)
    private String name;

    /** timor / nager / algorithm */
    @Column(length = 20)
    private String source;

    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}