package io.agenthub.runtime.skill.query;

import java.util.regex.Pattern;

/**
 * 技能查询的一个命名参数。所有参数从模型接收文本，按 {@link Type} 转换后交给 JDBC。
 */
public record QueryParam(String name, String description, Pattern allowedValues, Type type) {
    public enum Type { TEXT, INTEGER, NUMBER, DATE }

    public QueryParam {
        if (name == null || !name.matches("[a-z][a-z0-9_]{0,31}")) {
            throw new IllegalArgumentException("查询参数名须为小写字母开头的字母、数字或下划线");
        }
        if (description == null || description.isBlank() || description.length() > 300) {
            throw new IllegalArgumentException("查询参数 " + name + " 需要 1 至 300 字符的说明");
        }
        if (allowedValues == null || type == null) throw new IllegalArgumentException("查询参数 " + name + " 缺少校验规则");
    }

    /** 按类型把模型给出的文本转换为 JDBC 可接受的值；任何不合法输入都报 IllegalArgumentException。 */
    public Object convert(String value) {
        if (value == null || !allowedValues.matcher(value).matches()) {
            throw new IllegalArgumentException("参数 " + name + " 无效：" + description);
        }
        try {
            return switch (type) {
                // int 范围内用 int4，便于匹配 PG 函数的整型参数；超出再用 bigint
                case INTEGER -> integer(value);
                case NUMBER -> new java.math.BigDecimal(value);
                case DATE -> java.time.LocalDate.parse(value);
                case TEXT -> value;
            };
        } catch (java.time.DateTimeException | NumberFormatException e) {
            throw new IllegalArgumentException("参数 " + name + " 无效：" + description, e);
        }
    }

    /** 显式按 Object 返回，避免三元表达式把 Integer 和 Long 一起提升为 Long。 */
    private static Object integer(String value) {
        long parsed = Long.parseLong(value);
        return Math.abs(parsed) <= Integer.MAX_VALUE ? (Object) Integer.valueOf((int) parsed) : Long.valueOf(parsed);
    }
}
