package io.agenthub.runtime.tool.builtin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agenthub.runtime.policy.RunPolicy;
import io.agenthub.runtime.tool.ToolBinding;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 平台内置基础工具组：纯 JVM 内存执行，不连接外部系统，不访问文件系统或网络。
 * 统一以 {@code util_} 前缀命名，与用户登记的能力和技能查询严格隔离。
 */
public final class BuiltinTools {
    public static final String PREFIX = "util_";
    public static final String DATETIME = "datetime";
    public static final String CALCULATOR = "calculator";
    public static final String EXPORT = "export";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter ISO_DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String DEFAULT_TZ = "Asia/Shanghai";
    private static final int MAX_ROWS = 1000;
    private static final int DEFAULT_TOP_N = 20;
    private static final int MAX_TOP_N = 100;

    private static final List<Group> CATALOG = List.of(
            new Group(DATETIME, "日期与时间", "获取当前时间与时区信息，精确推算本周、上月、季度及同比环比日期区间。",
                    List.of("util_current_time", "util_date_range")),
            new Group(CALCULATOR, "精确计算与统计", "基于 BigDecimal 精确求值四则与聚合表达式，并对查询结果做求和、均值、占比与 TopN 分组汇总。",
                    List.of("util_calculate", "util_table_stats")),
            new Group(EXPORT, "表格与图表导出", "将结构化行数据格式化为标准 CSV / Markdown 表格，或生成前端可直接渲染的柱状图/折线图/饼图配置。",
                    List.of("util_format_table", "util_render_chart")));

    private static final Set<String> VALID_IDS = CATALOG.stream().map(Group::id)
            .collect(Collectors.toUnmodifiableSet());

    public record Group(String id, String name, String description, List<String> toolNames) {}

    private BuiltinTools() {}

    public static List<Group> catalog() {
        return CATALOG;
    }

    public static Set<String> validIds() {
        return VALID_IDS;
    }

    public static List<String> allToolNames() {
        return CATALOG.stream().flatMap(group -> group.toolNames().stream()).toList();
    }

    public static List<String> toolNames(List<String> groupIds) {
        if (groupIds == null || groupIds.isEmpty()) return List.of();
        var result = new ArrayList<String>();
        for (Group group : CATALOG) {
            if (groupIds.contains(group.id())) result.addAll(group.toolNames());
        }
        return result;
    }

    public static List<ToolBinding> bindings(List<String> groupIds) {
        if (groupIds == null || groupIds.isEmpty()) return List.of();
        var list = new ArrayList<ToolBinding>();
        var selected = new LinkedHashSet<>(groupIds);
        for (String id : selected) {
            switch (id) {
                case DATETIME -> {
                    list.add(currentTimeTool());
                    list.add(dateRangeTool());
                }
                case CALCULATOR -> {
                    list.add(calculateTool());
                    list.add(tableStatsTool());
                }
                case EXPORT -> {
                    list.add(formatTableTool());
                    list.add(renderChartTool());
                }
                default -> throw new IllegalArgumentException("未知的内置工具组：" + id);
            }
        }
        return list;
    }

    private static ToolBinding currentTimeTool() {
        Map<String, Object> schema = schema(
                Map.of("timezone", Map.of("type", "string", "description", "IANA 时区名，如 Asia/Shanghai，默认 Asia/Shanghai")),
                List.of());
        return readOnlyTool("util_current_time",
                "获取当前精确日期、时间、星期、季度及常用快捷日期（今天、昨天、本月起、上月起止、近7天起点）。",
                schema, input -> {
                    String tz = optionalString(input, "timezone", DEFAULT_TZ);
                    ZoneId zone = parseZone(tz);
                    ZonedDateTime now = ZonedDateTime.now(zone);
                    LocalDate today = now.toLocalDate();
                    LocalDate lastMonth = today.minusMonths(1);
                    var result = new LinkedHashMap<String, Object>();
                    result.put("date", ISO_DATE.format(today));
                    result.put("datetime", ISO_DATETIME.format(now));
                    result.put("timezone", zone.getId());
                    result.put("dayOfWeek", today.getDayOfWeek().name());
                    result.put("year", today.getYear());
                    result.put("month", today.getMonthValue());
                    result.put("quarter", (today.getMonthValue() - 1) / 3 + 1);
                    result.put("today", ISO_DATE.format(today));
                    result.put("yesterday", ISO_DATE.format(today.minusDays(1)));
                    result.put("monthStart", ISO_DATE.format(today.withDayOfMonth(1)));
                    result.put("lastMonthStart", ISO_DATE.format(lastMonth.withDayOfMonth(1)));
                    result.put("lastMonthEnd", ISO_DATE.format(lastMonth.withDayOfMonth(lastMonth.lengthOfMonth())));
                    result.put("last7DaysStart", ISO_DATE.format(today.minusDays(6)));
                    return JSON.writeValueAsString(result);
                });
    }

    private static ToolBinding dateRangeTool() {
        String presets = "today, yesterday, this_week, last_week, this_month, last_month, "
                + "this_quarter, last_quarter, last_7_days, last_30_days, ytd, yoy_last_month, yoy_this_month";
        Map<String, Object> schema = schema(
                Map.of(
                        "preset", Map.of("type", "string", "description", "预设区间：" + presets),
                        "baseDate", Map.of("type", "string", "description", "可选基准日期（YYYY-MM-DD），留空取今天")),
                List.of("preset"));
        return readOnlyTool("util_date_range",
                "按预设口径计算起止日期，并同时给出环比（previous）与同比（yoy）区间，避免模型手算日期出错。",
                schema, input -> {
                    String preset = requireString(input, "preset").toLowerCase(Locale.ROOT);
                    String baseStr = optionalString(input, "baseDate", "");
                    LocalDate base = baseStr.isBlank() ? LocalDate.now(ZoneId.of(DEFAULT_TZ)) : parseDate(baseStr);
                    LocalDate[] range = resolvePreset(preset, base);
                    LocalDate start = range[0];
                    LocalDate end = range[1];
                    long days = ChronoUnit.DAYS.between(start, end) + 1;
                    LocalDate[] prev = previousRange(preset, start, end, days);
                    var result = new LinkedHashMap<String, Object>();
                    result.put("preset", preset);
                    result.put("baseDate", ISO_DATE.format(base));
                    result.put("startDate", ISO_DATE.format(start));
                    result.put("endDate", ISO_DATE.format(end));
                    result.put("days", days);
                    result.put("previousStartDate", ISO_DATE.format(prev[0]));
                    result.put("previousEndDate", ISO_DATE.format(prev[1]));
                    result.put("yoyStartDate", ISO_DATE.format(start.minusYears(1)));
                    result.put("yoyEndDate", ISO_DATE.format(end.minusYears(1)));
                    return JSON.writeValueAsString(result);
                });
    }

    private static ToolBinding calculateTool() {
        Map<String, Object> schema = schema(
                Map.of(
                        "expression", Map.of("type", "string", "description",
                                "数学表达式，支持 + - * / % () 及 abs/round/min/max/pow 函数"),
                        "scale", Map.of("type", "integer", "description", "保留小数位数（0-10），默认 4")),
                List.of("expression"));
        return readOnlyTool("util_calculate",
                "使用 BigDecimal 精确计算数值表达式（如占比、同比环比增幅、加减乘除），返回精确结果和百分比形式。",
                schema, input -> {
                    String expression = requireString(input, "expression");
                    int scale = optionalInt(input, "scale", 4, 0, 10);
                    BigDecimal raw = MathExpression.evaluate(expression);
                    BigDecimal rounded = raw.setScale(scale, RoundingMode.HALF_UP).stripTrailingZeros();
                    BigDecimal pct = raw.multiply(BigDecimal.valueOf(100))
                            .setScale(Math.min(scale, 4), RoundingMode.HALF_UP).stripTrailingZeros();
                    var result = new LinkedHashMap<String, Object>();
                    result.put("expression", expression);
                    result.put("result", rounded.toPlainString());
                    result.put("percent", pct.toPlainString() + "%");
                    return JSON.writeValueAsString(result);
                });
    }

    private static ToolBinding tableStatsTool() {
        Map<String, Object> schema = schema(
                Map.of(
                        "rowsJson", Map.of("description", "行数据（JSON 数组字符串或数组对象，最多 1000 行）"),
                        "valueColumn", Map.of("type", "string", "description", "需要统计的数值列名"),
                        "groupBy", Map.of("type", "string", "description", "可选分组列名"),
                        "topN", Map.of("type", "integer", "description", "分组返回 TopN 条，默认 20，最大 100")),
                List.of("rowsJson", "valueColumn"));
        return readOnlyTool("util_table_stats",
                "对表格数据做精确统计：全局计数、求和、均值、最小/最大值；传入 groupBy 时按分组聚合、计算占比并按求和降序返回 TopN。",
                schema, input -> {
                    List<Map<String, Object>> rows = parseRows(input.get("rowsJson"));
                    String valueCol = requireString(input, "valueColumn");
                    String groupCol = optionalString(input, "groupBy", "");
                    int topN = optionalInt(input, "topN", DEFAULT_TOP_N, 1, MAX_TOP_N);

                    var stats = new LinkedHashMap<String, Object>();
                    stats.put("rowCount", rows.size());
                    stats.put("valueColumn", valueCol);
                    Accumulator total = new Accumulator();
                    Map<String, Accumulator> groups = new LinkedHashMap<>();
                    int skipped = 0;

                    for (Map<String, Object> row : rows) {
                        BigDecimal num = parseNumberValue(getCell(row, valueCol));
                        if (num == null) {
                            skipped++;
                            continue;
                        }
                        total.add(num);
                        if (!groupCol.isBlank()) {
                            Object gv = getCell(row, groupCol);
                            String key = gv == null ? "(空)" : String.valueOf(gv);
                            groups.computeIfAbsent(key, ignored -> new Accumulator()).add(num);
                        }
                    }

                    stats.put("validCount", total.count);
                    stats.put("skippedCount", skipped);
                    stats.put("sum", total.count == 0 ? "0" : formatDecimal(total.sum));
                    stats.put("avg", total.count == 0 ? null : formatDecimal(total.avg()));
                    stats.put("min", total.count == 0 ? null : formatDecimal(total.min));
                    stats.put("max", total.count == 0 ? null : formatDecimal(total.max));

                    if (!groupCol.isBlank()) {
                        BigDecimal grandSum = total.sum;
                        List<Map<String, Object>> groupRows = groups.entrySet().stream()
                                .sorted(Comparator.<Map.Entry<String, Accumulator>, BigDecimal>comparing(
                                        entry -> entry.getValue().sum).reversed())
                                .limit(topN)
                                .map(entry -> {
                                    Accumulator acc = entry.getValue();
                                    var item = new LinkedHashMap<String, Object>();
                                    item.put(groupCol, entry.getKey());
                                    item.put("count", acc.count);
                                    item.put("sum", formatDecimal(acc.sum));
                                    item.put("avg", formatDecimal(acc.avg()));
                                    item.put("min", formatDecimal(acc.min));
                                    item.put("max", formatDecimal(acc.max));
                                    item.put("sharePct", grandSum.compareTo(BigDecimal.ZERO) == 0
                                            ? "0"
                                            : acc.sum.multiply(BigDecimal.valueOf(100))
                                                    .divide(grandSum, 2, RoundingMode.HALF_UP)
                                                    .stripTrailingZeros().toPlainString());
                                    return (Map<String, Object>) item;
                                })
                                .toList();
                        stats.put("groupBy", groupCol);
                        stats.put("groupCount", groups.size());
                        stats.put("groups", groupRows);
                    }
                    return JSON.writeValueAsString(stats);
                });
    }

    private static ToolBinding formatTableTool() {
        Map<String, Object> schema = schema(
                Map.of(
                        "rowsJson", Map.of("description", "行数据（JSON 数组字符串或数组对象，最多 1000 行）"),
                        "format", Map.of("type", "string", "description", "输出格式：csv 或 markdown"),
                        "columns", Map.of("type", "string", "description", "可选列名，英文逗号分隔；留空按行数据键顺序输出")),
                List.of("rowsJson", "format"));
        return readOnlyTool("util_format_table",
                "将查询结果格式化为 RFC-4180 标准 CSV 或 Markdown 表格；CSV 结果可在运行详情中直接下载。",
                schema, input -> {
                    List<Map<String, Object>> rows = parseRows(input.get("rowsJson"));
                    String format = requireString(input, "format").toLowerCase(Locale.ROOT);
                    if (!"csv".equals(format) && !"markdown".equals(format)) {
                        throw new IllegalArgumentException("format 仅支持 csv 或 markdown");
                    }
                    String colSpec = optionalString(input, "columns", "");
                    List<String> columns = resolveColumns(rows, colSpec);
                    if (columns.isEmpty()) {
                        return "csv".equals(format) ? "" : "| 无数据 |\n| --- |";
                    }
                    return "csv".equals(format) ? toCsv(rows, columns) : toMarkdown(rows, columns);
                });
    }

    private static ToolBinding renderChartTool() {
        Map<String, Object> schema = schema(
                Map.of(
                        "rowsJson", Map.of("description", "行数据（JSON 数组字符串或数组对象，最多 1000 行）"),
                        "chartType", Map.of("type", "string", "description", "图表类型：bar（柱状图）、line（折线图）或 pie（饼图）"),
                        "title", Map.of("type", "string", "description", "图表标题"),
                        "xColumn", Map.of("type", "string", "description", "类目或日期列名（饼图为分类列名）"),
                        "yColumn", Map.of("type", "string", "description", "数值列名"),
                        "unit", Map.of("type", "string", "description", "可选数值单位，如 吨、%"),
                        "seriesColumn", Map.of("type", "string", "description", "可选分组系列列名（用于多系列柱状图或折线图）")),
                List.of("rowsJson", "chartType", "title", "xColumn", "yColumn"));
        return readOnlyTool("util_render_chart",
                "根据真实查询结果生成前端可直接渲染的交互式图表块（```chart ... ```）。最终回复中请原样输出返回的图表块。",
                schema, input -> {
                    List<Map<String, Object>> rows = parseRows(input.get("rowsJson"));
                    String type = requireString(input, "chartType").toLowerCase(Locale.ROOT);
                    if (!"bar".equals(type) && !"line".equals(type) && !"pie".equals(type)) {
                        throw new IllegalArgumentException("chartType 仅支持 bar、line 或 pie");
                    }
                    String title = requireString(input, "title");
                    String xCol = requireString(input, "xColumn");
                    String yCol = requireString(input, "yColumn");
                    String unit = optionalString(input, "unit", "");
                    String seriesCol = "pie".equals(type) ? "" : optionalString(input, "seriesColumn", "");

                    var labels = new LinkedHashSet<String>();
                    var seriesOrder = new LinkedHashSet<String>();
                    var matrix = new LinkedHashMap<String, Map<String, BigDecimal>>();
                    int validPoints = 0;

                    for (Map<String, Object> row : rows) {
                        Object rawX = getCell(row, xCol);
                        BigDecimal yVal = parseNumberValue(getCell(row, yCol));
                        if (rawX == null || yVal == null) continue;
                        String label = String.valueOf(rawX).strip();
                        if (label.isEmpty()) continue;
                        String seriesName = seriesCol.isBlank()
                                ? yCol
                                : (getCell(row, seriesCol) == null ? "(空)" : String.valueOf(getCell(row, seriesCol)).strip());
                        labels.add(label);
                        seriesOrder.add(seriesName);
                        matrix.computeIfAbsent(seriesName, ignored -> new LinkedHashMap<>())
                                .merge(label, yVal, (a, b) -> a.add(b, MathContext.DECIMAL128));
                        validPoints++;
                    }
                    if (validPoints == 0) {
                        throw new IllegalArgumentException("未找到可用于绘图的有效数据（请检查 xColumn=" + xCol + " 与 yColumn=" + yCol + "）");
                    }

                    List<String> labelList = List.copyOf(labels);
                    List<Map<String, Object>> seriesList = new ArrayList<>();
                    for (String seriesName : seriesOrder) {
                        Map<String, BigDecimal> byLabel = matrix.getOrDefault(seriesName, Map.of());
                        List<BigDecimal> values = labelList.stream()
                                .map(label -> {
                                    BigDecimal v = byLabel.getOrDefault(label, BigDecimal.ZERO);
                                    return v.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros();
                                })
                                .toList();
                        var item = new LinkedHashMap<String, Object>();
                        item.put("name", seriesName);
                        item.put("values", values);
                        seriesList.add(item);
                    }

                    var chart = new LinkedHashMap<String, Object>();
                    chart.put("type", type);
                    chart.put("title", title);
                    if (!unit.isBlank()) chart.put("unit", unit);
                    chart.put("labels", labelList);
                    chart.put("series", seriesList);
                    return "```chart\n" + JSON.writeValueAsString(chart) + "\n```";
                });
    }

    private static Object getCell(Map<String, Object> row, String column) {
        if (row.containsKey(column)) return row.get(column);
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(column)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static LocalDate[] resolvePreset(String preset, LocalDate base) {
        return switch (preset) {
            case "today" -> new LocalDate[] {base, base};
            case "yesterday" -> new LocalDate[] {base.minusDays(1), base.minusDays(1)};
            case "this_week" -> {
                LocalDate start = base.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                yield new LocalDate[] {start, start.plusDays(6)};
            }
            case "last_week" -> {
                LocalDate start = base.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
                yield new LocalDate[] {start, start.plusDays(6)};
            }
            case "this_month" -> new LocalDate[] {base.withDayOfMonth(1), base.withDayOfMonth(base.lengthOfMonth())};
            case "last_month" -> {
                LocalDate prev = base.minusMonths(1);
                yield new LocalDate[] {prev.withDayOfMonth(1), prev.withDayOfMonth(prev.lengthOfMonth())};
            }
            case "this_quarter" -> {
                int qStartMonth = ((base.getMonthValue() - 1) / 3) * 3 + 1;
                LocalDate start = LocalDate.of(base.getYear(), qStartMonth, 1);
                LocalDate end = start.plusMonths(2).withDayOfMonth(start.plusMonths(2).lengthOfMonth());
                yield new LocalDate[] {start, end};
            }
            case "last_quarter" -> {
                int qStartMonth = ((base.getMonthValue() - 1) / 3) * 3 + 1;
                LocalDate start = LocalDate.of(base.getYear(), qStartMonth, 1).minusMonths(3);
                LocalDate end = start.plusMonths(2).withDayOfMonth(start.plusMonths(2).lengthOfMonth());
                yield new LocalDate[] {start, end};
            }
            case "last_7_days" -> new LocalDate[] {base.minusDays(6), base};
            case "last_30_days" -> new LocalDate[] {base.minusDays(29), base};
            case "ytd" -> new LocalDate[] {LocalDate.of(base.getYear(), 1, 1), base};
            case "yoy_last_month" -> {
                LocalDate prev = base.minusMonths(1).minusYears(1);
                yield new LocalDate[] {prev.withDayOfMonth(1), prev.withDayOfMonth(prev.lengthOfMonth())};
            }
            case "yoy_this_month" -> {
                LocalDate prev = base.minusYears(1);
                yield new LocalDate[] {prev.withDayOfMonth(1), prev.withDayOfMonth(prev.lengthOfMonth())};
            }
            default -> throw new IllegalArgumentException("不支持的日期预设：" + preset);
        };
    }

    private static LocalDate[] previousRange(String preset, LocalDate start, LocalDate end, long days) {
        return switch (preset) {
            case "this_month", "last_month", "yoy_last_month", "yoy_this_month" -> {
                LocalDate prev = start.minusMonths(1);
                yield new LocalDate[] {prev.withDayOfMonth(1), prev.withDayOfMonth(prev.lengthOfMonth())};
            }
            case "this_quarter", "last_quarter" -> {
                LocalDate prevStart = start.minusMonths(3);
                LocalDate prevEnd = prevStart.plusMonths(2).withDayOfMonth(prevStart.plusMonths(2).lengthOfMonth());
                yield new LocalDate[] {prevStart, prevEnd};
            }
            case "ytd" -> new LocalDate[] {start.minusYears(1), end.minusYears(1)};
            default -> new LocalDate[] {start.minusDays(days), start.minusDays(1)};
        };
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> parseRows(Object raw) throws Exception {
        List<Map<String, Object>> rows;
        if (raw instanceof String text) {
            if (text.isBlank()) throw new IllegalArgumentException("rowsJson 不能为空");
            rows = JSON.readValue(text, new TypeReference<>() {});
        } else if (raw instanceof List<?> list) {
            rows = new ArrayList<>(list.size());
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    throw new IllegalArgumentException("rowsJson 中的每一行必须是 JSON 对象");
                }
                var copy = new LinkedHashMap<String, Object>();
                map.forEach((k, v) -> copy.put(String.valueOf(k), v));
                rows.add(copy);
            }
        } else {
            throw new IllegalArgumentException("rowsJson 必须是 JSON 数组字符串或数组对象");
        }
        if (rows.size() > MAX_ROWS) {
            throw new IllegalArgumentException("单次最多处理 " + MAX_ROWS + " 行数据");
        }
        return rows;
    }

    private static List<String> resolveColumns(List<Map<String, Object>> rows, String colSpec) {
        if (!colSpec.isBlank()) {
            return Arrays.stream(colSpec.split(","))
                    .map(String::strip)
                    .filter(s -> !s.isEmpty())
                    .toList();
        }
        var seen = new LinkedHashSet<String>();
        for (Map<String, Object> row : rows) {
            seen.addAll(row.keySet());
        }
        return List.copyOf(seen);
    }

    private static String toCsv(List<Map<String, Object>> rows, List<String> columns) {
        var sb = new StringBuilder();
        sb.append(columns.stream().map(BuiltinTools::csvCell).collect(Collectors.joining(",")));
        for (Map<String, Object> row : rows) {
            sb.append('\n');
            sb.append(columns.stream()
                    .map(col -> csvCell(getCell(row, col) == null ? "" : String.valueOf(getCell(row, col))))
                    .collect(Collectors.joining(",")));
        }
        return sb.toString();
    }

    private static String csvCell(String value) {
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private static String toMarkdown(List<Map<String, Object>> rows, List<String> columns) {
        var sb = new StringBuilder();
        sb.append("| ").append(columns.stream().map(BuiltinTools::mdCell).collect(Collectors.joining(" | "))).append(" |\n");
        sb.append("| ").append(columns.stream().map(c -> "---").collect(Collectors.joining(" | "))).append(" |");
        for (Map<String, Object> row : rows) {
            sb.append("\n| ")
                    .append(columns.stream()
                            .map(col -> mdCell(getCell(row, col) == null ? "" : String.valueOf(getCell(row, col))))
                            .collect(Collectors.joining(" | ")))
                    .append(" |");
        }
        return sb.toString();
    }

    private static String mdCell(String value) {
        return value.replace("|", "\\|").replace("\r\n", "<br>").replace("\n", "<br>").replace("\r", "<br>");
    }

    private static BigDecimal parseNumberValue(Object value) {
        if (value == null) return null;
        if (value instanceof BigDecimal bd) return bd;
        if (value instanceof Number num) return new BigDecimal(num.toString());
        String str = String.valueOf(value).strip().replace(",", "");
        if (str.isEmpty()) return null;
        try {
            return new BigDecimal(str);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String formatDecimal(BigDecimal value) {
        if (value == null) return null;
        return value.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static ZoneId parseZone(String tz) {
        try {
            return ZoneId.of(tz);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("无效的时区：" + tz);
        }
    }

    private static LocalDate parseDate(String text) {
        try {
            return LocalDate.parse(text, ISO_DATE);
        } catch (Exception e) {
            throw new IllegalArgumentException("日期格式须为 YYYY-MM-DD：" + text);
        }
    }

    private static String requireString(Map<String, Object> input, String key) {
        Object value = input.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new IllegalArgumentException("缺少必填参数：" + key);
        }
        return String.valueOf(value).strip();
    }

    private static String optionalString(Map<String, Object> input, String key, String defaultValue) {
        Object value = input.get(key);
        if (value == null) return defaultValue;
        String str = String.valueOf(value).strip();
        return str.isEmpty() ? defaultValue : str;
    }

    private static int optionalInt(Map<String, Object> input, String key, int defaultValue, int min, int max) {
        Object value = input.get(key);
        if (value == null || String.valueOf(value).isBlank()) return defaultValue;
        int parsed;
        if (value instanceof Number num) {
            parsed = num.intValue();
        } else {
            try {
                parsed = Integer.parseInt(String.valueOf(value).strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " 必须是整数");
            }
        }
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException(key + " 须在 " + min + " 至 " + max + " 之间");
        }
        return parsed;
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        var result = new LinkedHashMap<String, Object>();
        result.put("type", "object");
        result.put("properties", properties);
        result.put("required", required);
        result.put("additionalProperties", false);
        return result;
    }

    @FunctionalInterface
    private interface Action {
        String run(Map<String, Object> input) throws Exception;
    }

    private static ToolBinding readOnlyTool(String name, String description, Map<String, Object> parameters, Action action) {
        return toolkit -> toolkit.registerAgentTool(new AgentTool() {
            @Override public String getName() { return name; }
            @Override public String getDescription() { return description; }
            @Override public boolean isReadOnly() { return true; }
            @Override public Map<String, Object> getParameters() { return parameters; }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam call) {
                Map<String, Object> input = call.getInput() == null ? Map.of() : call.getInput();
                return Mono.fromCallable(() -> ToolResultBlock.text(action.run(input)).withState(ToolResultState.SUCCESS))
                        .subscribeOn(Schedulers.boundedElastic())
                        .timeout(RunPolicy.TOOL_TIMEOUT)
                        .onErrorResume(e -> {
                            String msg = e.getMessage();
                            return Mono.just(ToolResultBlock.error(
                                    msg == null || msg.isBlank() ? "内置工具执行失败" : msg));
                        });
            }
        });
    }

    private static final class Accumulator {
        int count;
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal min;
        BigDecimal max;

        void add(BigDecimal value) {
            count++;
            sum = sum.add(value, MathContext.DECIMAL128);
            min = min == null ? value : min.min(value);
            max = max == null ? value : max.max(value);
        }

        BigDecimal avg() {
            return sum.divide(BigDecimal.valueOf(count), MathContext.DECIMAL128);
        }
    }
}
