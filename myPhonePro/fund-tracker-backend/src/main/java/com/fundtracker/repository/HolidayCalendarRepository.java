package com.fundtracker.repository;

import com.fundtracker.model.entity.HolidayCalendar;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface HolidayCalendarRepository extends JpaRepository<HolidayCalendar, String> {

    List<HolidayCalendar> findByMarket(String market);

    List<HolidayCalendar> findByMarketAndHolidayDateBetween(String market, LocalDate start, LocalDate end);

    Optional<HolidayCalendar> findByMarketAndHolidayDate(String market, LocalDate date);

    long countByMarketAndHolidayDateBetween(String market, LocalDate start, LocalDate end);
}