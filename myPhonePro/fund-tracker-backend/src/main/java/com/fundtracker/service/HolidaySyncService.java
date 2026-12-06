package com.fundtracker.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fundtracker.common.HttpClientWrapper;
import com.fundtracker.model.entity.HolidayCalendar;
import com.fundtracker.repository.HolidayCalendarRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.Year;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 节假日同步（2026-12-06）。
 *
 * 数据源：
 * - 中国：timor.tech，返回法定节假日与调休补班（只取 holiday=true 的放假日；
 *   补班日都是周末，A 股周末本就不开市，无需写入）
 * - 美国：Nager.Date 的联邦假日，但美股休市日 ≠ 联邦假日：
 *   · 排除哥伦布日、退伍军人节（美股照常开市）
 *   · 保留耶稣受难日（美股休市，接口只算州级假日，可能缺失 → 用复活节算法兜底）
 *
 * 设计原则：
 * - 接口失败保留旧数据，绝不清空；
 * - 拉到的条数低于下限视为残缺数据，拒绝写入；
 * - 写入后刷新 TradingCalendar 内存缓存；
 * - 每月 1 日 03:17 自动同步，启动时若缺当年数据则补拉。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HolidaySyncService {

    private static final String CHINA_URL = "https://timor.tech/api/holiday/year/%d";
    private static final String US_URL = "https://date.nager.at/api/v3/PublicHolidays/%d/US";
    private static final Map<String, String> HEADERS = Map.of(
            "User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
            "Accept", "application/json"
    );
    /** 残缺数据保护：低于该条数不写库（中国每年约 20~30 天，美国约 10 天） */
    private static final int MIN_CHINA = 12;
    private static final int MIN_US = 8;

    private final HolidayCalendarRepository holidayRepository;
    private final HttpClientWrapper http;
    private final ObjectMapper mapper;
    private final TradingCalendar tradingCalendar;

    public record SyncResult(boolean success, Map<String, Integer> counts, List<String> errors, String message) {}

    /** 同步当年 + 下一年 */
    public SyncResult syncAll() {
        int year = LocalDate.now().getYear();
        return syncYears(List.of(year, year + 1));
    }

    public SyncResult syncYears(List<Integer> years) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        counts.put("china", 0);
        counts.put("us", 0);

        for (int year : years) {
            try {
                Map<LocalDate, String> china = fetchChina(year);
                if (china == null) {
                    errors.add("中国 " + year + " 拉取失败");
                } else if (china.size() < MIN_CHINA) {
                    errors.add("中国 " + year + " 只返回 " + china.size() + " 条，判定为残缺数据，未写入");
                } else {
                    counts.merge("china", replaceYear("china", year, china, "timor"), Integer::sum);
                }
            } catch (Exception e) {
                errors.add("中国 " + year + " 异常: " + e.getMessage());
                log.warn("同步中国节假日失败 {}: {}", year, e.getMessage());
            }

            try {
                Map<LocalDate, String> us = fetchUs(year);
                if (us == null) {
                    errors.add("美国 " + year + " 拉取失败");
                } else if (us.size() < MIN_US) {
                    errors.add("美国 " + year + " 只返回 " + us.size() + " 条，判定为残缺数据，未写入");
                } else {
                    counts.merge("us", replaceYear("us", year, us, "nager"), Integer::sum);
                }
            } catch (Exception e) {
                errors.add("美国 " + year + " 异常: " + e.getMessage());
                log.warn("同步美国节假日失败 {}: {}", year, e.getMessage());
            }
        }

        tradingCalendar.reload();
        boolean success = errors.isEmpty();
        String message = success
                ? "节假日同步完成：中国 " + counts.get("china") + " 天，美国 " + counts.get("us") + " 天"
                : "部分失败（旧数据已保留）：" + String.join("；", errors);
        log.info("[节假日同步] {}", message);
        return new SyncResult(success, counts, errors, message);
    }

    // ---------- 中国 ----------

    private Map<LocalDate, String> fetchChina(int year) throws Exception {
        String body = http.getText(CHINA_URL.formatted(year), HEADERS);
        if (body == null || body.isBlank()) {
            return null;
        }
        JsonNode root = mapper.readTree(body);
        if (root.path("code").asInt(-1) != 0) {
            log.warn("timor 返回异常 code={}", root.path("code").asInt());
            return null;
        }
        JsonNode holiday = root.path("holiday");
        if (!holiday.isObject()) {
            return null;
        }
        Map<LocalDate, String> result = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = holiday.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode v = e.getValue();
            if (!v.path("holiday").asBoolean(false)) {
                continue; // 补班日不写入：周末本就不开市
            }
            String date = v.path("date").asText("");
            try {
                result.put(LocalDate.parse(date), v.path("name").asText("节假日"));
            } catch (Exception ignore) {
                log.warn("中国节假日日期无法解析: {}", date);
            }
        }
        return result;
    }

    // ---------- 美国 ----------

    private Map<LocalDate, String> fetchUs(int year) throws Exception {
        String body = http.getText(US_URL.formatted(year), HEADERS);
        if (body == null || body.isBlank()) {
            return null;
        }
        JsonNode arr = mapper.readTree(body);
        if (!arr.isArray()) {
            return null;
        }
        Map<LocalDate, String> result = new LinkedHashMap<>();
        for (JsonNode item : arr) {
            String name = item.path("name").asText("");
            String localName = item.path("localName").asText("");
            boolean global = item.path("global").asBoolean(false);
            boolean publicOrBank = false;
            for (JsonNode t : item.path("types")) {
                String type = t.asText("");
                if ("Public".equals(type) || "Bank".equals(type)) {
                    publicOrBank = true;
                    break;
                }
            }
            String lower = name.toLowerCase(Locale.ROOT);
            boolean goodFriday = lower.contains("good friday");
            // 美股开市的联邦假日：哥伦布日 / 退伍军人节
            boolean nyseOpen = lower.contains("columbus") || lower.contains("veterans")
                    || lower.contains("indigenous peoples");
            if (nyseOpen) {
                continue;
            }
            if (!goodFriday && !(global && publicOrBank)) {
                continue;
            }
            String date = item.path("date").asText("");
            try {
                result.put(LocalDate.parse(date), localName.isBlank() ? name : localName);
            } catch (Exception ignore) {
                log.warn("美国节假日日期无法解析: {}", date);
            }
        }
        // 耶稣受难日：美股休市，但接口可能只在个别州出现，统一用算法兜底
        LocalDate goodFriday = goodFriday(year);
        result.putIfAbsent(goodFriday, "Good Friday（复活节算法）");
        return result;
    }

    /** 复活节前的周五（Meeus/Jones/Butcher 算法） */
    static LocalDate goodFriday(int year) {
        int a = year % 19;
        int b = year / 100;
        int c = year % 100;
        int d = b / 4;
        int e = b % 4;
        int f = (b + 8) / 25;
        int g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4;
        int k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31;
        int day = ((h + l - 7 * m + 114) % 31) + 1;
        return LocalDate.of(year, month, day).minusDays(2);
    }

    // ---------- 写库 ----------

    /**
     * 用拉到的数据替换某市场某年：新增/更新，并删除接口已不再返回的旧行。
     * 只在 fetch 成功且条数合理时调用，保证接口失败不会清空数据。
     */
    private int replaceYear(String market, int year, Map<LocalDate, String> fetched, String source) {
        LocalDate start = LocalDate.of(year, 1, 1);
        LocalDate end = LocalDate.of(year, 12, 31);
        List<HolidayCalendar> existing = holidayRepository
                .findByMarketAndHolidayDateBetween(market, start, end);
        Map<LocalDate, HolidayCalendar> existingMap = existing.stream()
                .collect(Collectors.toMap(HolidayCalendar::getHolidayDate, h -> h, (a, b) -> a));

        List<HolidayCalendar> toSave = new ArrayList<>();
        for (Map.Entry<LocalDate, String> e : fetched.entrySet()) {
            HolidayCalendar row = existingMap.remove(e.getKey());
            if (row == null) {
                row = HolidayCalendar.builder()
                        .id(UUID.randomUUID().toString().replace("-", ""))
                        .market(market)
                        .holidayDate(e.getKey())
                        .build();
            }
            row.setName(e.getValue());
            row.setSource(source);
            toSave.add(row);
        }
        // 剩余的是接口已不再返回的旧行（例如修正后的日期）
        List<HolidayCalendar> toDelete = new ArrayList<>(existingMap.values());

        holidayRepository.saveAll(toSave);
        if (!toDelete.isEmpty()) {
            holidayRepository.deleteAllInBatch(toDelete);
        }
        log.info("[节假日同步] {} {}：写入 {} 天，清理 {} 条旧记录", market, year, toSave.size(), toDelete.size());
        return toSave.size();
    }

    // ---------- 状态 ----------

    /** 各市场覆盖年份与最近更新时间（给页面/接口展示） */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String market : List.of("china", "us")) {
            List<HolidayCalendar> rows = holidayRepository.findByMarket(market);
            Set<Integer> years = rows.stream()
                    .map(r -> r.getHolidayDate().getYear())
                    .collect(Collectors.toCollection(TreeSet::new));
            String lastUpdated = rows.stream()
                    .map(HolidayCalendar::getUpdatedAt)
                    .filter(Objects::nonNull)
                    .max(Comparator.naturalOrder())
                    .map(Object::toString)
                    .orElse(null);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("count", rows.size());
            m.put("years", years);
            m.put("lastUpdatedAt", lastUpdated);
            out.put(market, m);
        }
        return out;
    }

    /** 当前年份（供调用方判断） */
    public int currentYear() {
        return Year.now().getValue();
    }
}