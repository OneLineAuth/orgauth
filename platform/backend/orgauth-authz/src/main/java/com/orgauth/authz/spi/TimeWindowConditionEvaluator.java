package com.orgauth.authz.spi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.EvalRequest;
import com.orgauth.spi.EvalResult;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v1.3 S2：周期性时间窗求值（{@link ConditionEvaluator} 的首个正式实现）。
 *
 * <h2>为什么是 JSON 结构而不是字符串 DSL</h2>
 * <p>表达式只描述"哪几天 + 从几点到几点"，没有布尔组合、没有函数、没有字段引用。
 * 用 JSON 对象承载，求值器只做<b>结构校验 + 时间区间判断</b>，不引入任何表达式解析器
 * （硬约束：不做字符串 DSL）。客户要的是"四班三运转"这类周期，不是一门语言。</p>
 *
 * <h2>唯一合法结构</h2>
 * <pre>{@code
 * {"tz":"Asia/Shanghai",
 *  "windows":[{"days":["MON","TUE","WED","THU","FRI"],"from":"08:00","to":"20:00"}]}
 * }</pre>
 * <ul>
 *   <li>{@code tz}：必填，IANA 时区；非法时区直接 false；</li>
 *   <li>{@code windows}：必填且非空数组；</li>
 *   <li>{@code days}：可省略（= 每天）；取值 MON..SUN；<b>跨零点窗口按开始日归属</b>；</li>
 *   <li>{@code from}/{@code to}：必填，严格 {@code HH:mm}，区间为 <b>[from, to)</b>；</li>
 *   <li>{@code from > to} = 跨零点；{@code from == to} 视为非法（语义不明确，收紧为 false）。</li>
 * </ul>
 *
 * <h2>失败语义</h2>
 * <p>非法 JSON / 缺字段 / 非法时区 / 非法日期或时间 / 未知字段 / 无 {@code as_of}
 * 全部返回 {@code false} + reason，绝不返回 true、绝不跳过。求值器只返回布尔事实，
 * 不返回 ALLOW/DENY（I3）。</p>
 *
 * <p><b>不读系统当前时间</b>：只用 {@link com.orgauth.spi.EvalContext#now()}
 * （调用方按 {@code context.as_of} 填充），否则历史回放会拿到"今天"的答案。</p>
 */
@Component
@Order(100)
public final class TimeWindowConditionEvaluator implements ConditionEvaluator {

    /** 表达式版本：结构不变时只升求值实现，不改 DDL。 */
    public static final String DSL_VERSION = "time-window-json/1.0";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern HH_MM = Pattern.compile("^([01][0-9]|2[0-3]):([0-5][0-9])$");
    private static final Set<String> TOP_LEVEL_FIELDS = Set.of("tz", "windows");
    private static final Set<String> WINDOW_FIELDS = Set.of("days", "from", "to");
    private static final Set<DayOfWeek> EVERY_DAY = EnumSet.allOf(DayOfWeek.class);

    @Override
    public EvalResult evaluate(EvalRequest request) {
        try {
            return evaluateOrFalse(request);
        } catch (InvalidExpression e) {
            return EvalResult.falseResult(e.getMessage(), DSL_VERSION);
        } catch (RuntimeException e) {
            // 兜底：求值器自身任何异常都不得变成 true，也不得把 /check 打挂。
            return EvalResult.falseResult("EVAL_ERROR:" + e.getClass().getSimpleName(),
                    DSL_VERSION);
        }
    }

    @Override
    public int getOrder() {
        return 100;
    }

    private EvalResult evaluateOrFalse(EvalRequest request) {
        if (request == null || request.context() == null) {
            return EvalResult.falseResult("MISSING_CONTEXT", DSL_VERSION);
        }
        Instant asOf = request.context().now();
        if (asOf == null) {
            return EvalResult.falseResult("MISSING_AS_OF", DSL_VERSION);
        }
        JsonNode root = parse(request.expression());
        if (!root.isObject()) {
            return EvalResult.falseResult("NOT_OBJECT", DSL_VERSION);
        }
        requireOnlyFields(root, TOP_LEVEL_FIELDS, "ROOT");

        JsonNode tzNode = root.get("tz");
        if (tzNode == null || !tzNode.isTextual() || tzNode.asText().isBlank()) {
            return EvalResult.falseResult("MISSING_TZ", DSL_VERSION);
        }
        ZoneId zone;
        try {
            zone = ZoneId.of(tzNode.asText().trim());
        } catch (RuntimeException e) {
            return EvalResult.falseResult("INVALID_TIMEZONE", DSL_VERSION);
        }

        JsonNode windowsNode = root.get("windows");
        if (windowsNode == null || !windowsNode.isArray()) {
            return EvalResult.falseResult("MISSING_WINDOWS", DSL_VERSION);
        }
        if (windowsNode.isEmpty()) {
            return EvalResult.falseResult("EMPTY_WINDOWS", DSL_VERSION);
        }

        List<Window> windows = new ArrayList<>(windowsNode.size());
        for (int i = 0; i < windowsNode.size(); i++) {
            windows.add(parseWindow(windowsNode.get(i), i));
        }

        ZonedDateTime local = asOf.atZone(zone);
        for (Window window : windows) {
            if (window.matches(local)) {
                return new EvalResult(true, List.of("tz", "windows"), DSL_VERSION,
                        "WINDOW_MATCH", false);
            }
        }
        return EvalResult.falseResult("WINDOW_MISS", DSL_VERSION);
    }

    private static JsonNode parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new InvalidExpression("EMPTY_EXPRESSION");
        }
        try {
            JsonNode root = JSON.readTree(expression);
            if (root == null || root.isNull()) {
                throw new InvalidExpression("EMPTY_EXPRESSION");
            }
            return root;
        } catch (InvalidExpression e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidExpression("INVALID_JSON");
        }
    }

    private static Window parseWindow(JsonNode node, int index) {
        String prefix = "WINDOW[" + index + "]:";
        if (node == null || !node.isObject()) {
            throw new InvalidExpression(prefix + "NOT_OBJECT");
        }
        requireOnlyFields(node, WINDOW_FIELDS, prefix);

        Set<DayOfWeek> days = parseDays(node.get("days"), prefix);
        LocalTime from = parseTime(node.get("from"), prefix + "FROM");
        LocalTime to = parseTime(node.get("to"), prefix + "TO");
        if (from.equals(to)) {
            throw new InvalidExpression(prefix + "FROM_EQUALS_TO");
        }
        return new Window(days, from, to, from.isAfter(to));
    }

    private static Set<DayOfWeek> parseDays(JsonNode node, String prefix) {
        if (node == null || node.isNull()) {
            return EVERY_DAY;
        }
        if (!node.isArray()) {
            throw new InvalidExpression(prefix + "DAYS_NOT_ARRAY");
        }
        if (node.isEmpty()) {
            throw new InvalidExpression(prefix + "EMPTY_DAYS");
        }
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        for (JsonNode dayNode : node) {
            if (dayNode == null || !dayNode.isTextual()) {
                throw new InvalidExpression(prefix + "DAY_NOT_TEXT");
            }
            DayOfWeek day = parseDay(dayNode.asText(), prefix);
            if (!days.add(day)) {
                throw new InvalidExpression(prefix + "DUPLICATE_DAY");
            }
        }
        return days;
    }

    private static DayOfWeek parseDay(String text, String prefix) {
        if (text == null) {
            throw new InvalidExpression(prefix + "DAY_NOT_TEXT");
        }
        return switch (text.trim().toUpperCase(Locale.ROOT)) {
            case "MON" -> DayOfWeek.MONDAY;
            case "TUE" -> DayOfWeek.TUESDAY;
            case "WED" -> DayOfWeek.WEDNESDAY;
            case "THU" -> DayOfWeek.THURSDAY;
            case "FRI" -> DayOfWeek.FRIDAY;
            case "SAT" -> DayOfWeek.SATURDAY;
            case "SUN" -> DayOfWeek.SUNDAY;
            default -> throw new InvalidExpression(prefix + "UNKNOWN_DAY:" + text);
        };
    }

    private static LocalTime parseTime(JsonNode node, String field) {
        if (node == null || !node.isTextual()) {
            throw new InvalidExpression(field + "_MISSING");
        }
        Matcher matcher = HH_MM.matcher(node.asText());
        if (!matcher.matches()) {
            throw new InvalidExpression(field + "_INVALID");
        }
        // 正则已把小时限制在 00-23、分钟限制在 00-59，以下转换不会越界。
        return LocalTime.of(Integer.parseInt(matcher.group(1)),
                Integer.parseInt(matcher.group(2)));
    }

    private static void requireOnlyFields(JsonNode node, Set<String> allowed, String prefix) {
        node.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name)) {
                throw new InvalidExpression(prefix + "UNKNOWN_FIELD:" + name);
            }
        });
    }

    /**
     * 单个周期性窗口。[from, to) 区间；跨零点时 {@code to} 落在次日的 00:00 之后。
     */
    private record Window(Set<DayOfWeek> days, LocalTime from, LocalTime to,
                          boolean crossMidnight) {

        boolean matches(ZonedDateTime at) {
            LocalTime time = at.toLocalTime();
            DayOfWeek day = at.getDayOfWeek();
            if (crossMidnight) {
                // 当天这一段：day 命中且 time >= from
                if (days.contains(day) && !time.isBefore(from)) {
                    return true;
                }
                // 次日凌晨这一段：开始日 = 前一天
                return days.contains(day.minus(1)) && time.isBefore(to);
            }
            return days.contains(day) && !time.isBefore(from) && time.isBefore(to);
        }
    }

    /** 内部异常只携带可解释 reason，不跨 SPI 边界泄漏堆栈。 */
    private static final class InvalidExpression extends RuntimeException {
        private InvalidExpression(String reason) {
            super(reason);
        }
    }
}
