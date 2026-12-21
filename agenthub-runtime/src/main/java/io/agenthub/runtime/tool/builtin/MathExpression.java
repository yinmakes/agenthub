package io.agenthub.runtime.tool.builtin;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 纯 Java {@link BigDecimal} 递归下降表达式求值器。
 * 不使用任何脚本引擎或反射，限制表达式长度、递归深度与指数范围。
 */
public final class MathExpression {
    private static final int MAX_LENGTH = 500;
    private static final int MAX_DEPTH = 32;
    private static final int MAX_POW_EXP = 20;
    private static final int MAX_SCALE = 10;
    private static final MathContext MC = MathContext.DECIMAL128;

    private final String input;
    private int pos;

    private MathExpression(String input) {
        this.input = input;
    }

    public static BigDecimal evaluate(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("表达式不能为空");
        }
        String trimmed = expression.strip();
        if (trimmed.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("表达式长度不能超过 " + MAX_LENGTH + " 个字符");
        }
        var parser = new MathExpression(trimmed);
        BigDecimal value = parser.parseExpression(0);
        parser.skipSpaces();
        if (parser.pos != parser.input.length()) {
            throw new IllegalArgumentException("无法识别的表达式内容（位置 " + (parser.pos + 1) + "）");
        }
        return value;
    }

    private BigDecimal parseExpression(int depth) {
        checkDepth(depth);
        BigDecimal value = parseTerm(depth + 1);
        while (true) {
            skipSpaces();
            if (eat('+')) {
                value = value.add(parseTerm(depth + 1), MC);
            } else if (eat('-')) {
                value = value.subtract(parseTerm(depth + 1), MC);
            } else {
                return value;
            }
        }
    }

    private BigDecimal parseTerm(int depth) {
        checkDepth(depth);
        BigDecimal value = parseUnary(depth + 1);
        while (true) {
            skipSpaces();
            if (eat('*')) {
                value = value.multiply(parseUnary(depth + 1), MC);
            } else if (eat('/')) {
                BigDecimal divisor = parseUnary(depth + 1);
                if (divisor.compareTo(BigDecimal.ZERO) == 0) {
                    throw new IllegalArgumentException("除数不能为 0");
                }
                value = value.divide(divisor, MC);
            } else if (eat('%')) {
                BigDecimal divisor = parseUnary(depth + 1);
                if (divisor.compareTo(BigDecimal.ZERO) == 0) {
                    throw new IllegalArgumentException("取余除数不能为 0");
                }
                value = value.remainder(divisor, MC);
            } else {
                return value;
            }
        }
    }

    private BigDecimal parseUnary(int depth) {
        checkDepth(depth);
        skipSpaces();
        if (eat('+')) return parseUnary(depth + 1);
        if (eat('-')) return parseUnary(depth + 1).negate();
        return parsePrimary(depth + 1);
    }

    private BigDecimal parsePrimary(int depth) {
        checkDepth(depth);
        skipSpaces();
        if (eat('(')) {
            BigDecimal inner = parseExpression(depth + 1);
            skipSpaces();
            if (!eat(')')) throw new IllegalArgumentException("缺少右括号 ')'");
            return inner;
        }
        if (pos >= input.length()) {
            throw new IllegalArgumentException("表达式不完整");
        }
        char ch = input.charAt(pos);
        if (Character.isDigit(ch) || ch == '.') {
            return parseNumber();
        }
        if (Character.isLetter(ch)) {
            return parseFunction(depth + 1);
        }
        throw new IllegalArgumentException("表达式包含不支持的字符：'" + ch + "'");
    }

    private BigDecimal parseNumber() {
        int start = pos;
        boolean seenDot = false;
        while (pos < input.length()) {
            char ch = input.charAt(pos);
            if (Character.isDigit(ch)) {
                pos++;
            } else if (ch == '.' && !seenDot) {
                seenDot = true;
                pos++;
            } else {
                break;
            }
        }
        String token = input.substring(start, pos);
        if (".".equals(token)) {
            throw new IllegalArgumentException("无效的数字 '.'");
        }
        try {
            return new BigDecimal(token);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("无效的数字：" + token);
        }
    }

    private BigDecimal parseFunction(int depth) {
        int start = pos;
        while (pos < input.length() && Character.isLetter(input.charAt(pos))) {
            pos++;
        }
        String name = input.substring(start, pos).toLowerCase(Locale.ROOT);
        skipSpaces();
        if (!eat('(')) {
            throw new IllegalArgumentException("不支持的标识符或缺少 '('：" + name);
        }
        List<BigDecimal> args = new ArrayList<>();
        skipSpaces();
        if (!eat(')')) {
            do {
                args.add(parseExpression(depth + 1));
                skipSpaces();
            } while (eat(','));
            if (!eat(')')) {
                throw new IllegalArgumentException("函数 " + name + " 缺少右括号 ')'");
            }
        }
        return invoke(name, args);
    }

    private static BigDecimal invoke(String name, List<BigDecimal> args) {
        return switch (name) {
            case "abs" -> {
                requireArity(name, args, 1);
                yield args.getFirst().abs(MC);
            }
            case "round" -> {
                if (args.size() == 1) {
                    yield args.getFirst().setScale(0, RoundingMode.HALF_UP);
                }
                if (args.size() != 2) {
                    throw new IllegalArgumentException("round 支持 1 或 2 个参数");
                }
                int scale = toExactInt(args.get(1), "round 小数位");
                if (scale < 0 || scale > MAX_SCALE) {
                    throw new IllegalArgumentException("round 小数位须在 0 至 " + MAX_SCALE + " 之间");
                }
                yield args.getFirst().setScale(scale, RoundingMode.HALF_UP);
            }
            case "min" -> {
                if (args.isEmpty()) throw new IllegalArgumentException("min 至少需要 1 个参数");
                yield args.stream().min(BigDecimal::compareTo).orElseThrow();
            }
            case "max" -> {
                if (args.isEmpty()) throw new IllegalArgumentException("max 至少需要 1 个参数");
                yield args.stream().max(BigDecimal::compareTo).orElseThrow();
            }
            case "pow" -> {
                requireArity(name, args, 2);
                int exp = toExactInt(args.get(1), "pow 指数");
                if (Math.abs(exp) > MAX_POW_EXP) {
                    throw new IllegalArgumentException("pow 指数绝对值不能超过 " + MAX_POW_EXP);
                }
                if (exp < 0 && args.getFirst().compareTo(BigDecimal.ZERO) == 0) {
                    throw new IllegalArgumentException("0 的负次幂无定义");
                }
                yield args.getFirst().pow(exp, MC);
            }
            default -> throw new IllegalArgumentException("不支持的函数：" + name);
        };
    }

    private static void requireArity(String name, List<BigDecimal> args, int expected) {
        if (args.size() != expected) {
            throw new IllegalArgumentException("函数 " + name + " 需要 " + expected + " 个参数");
        }
    }

    private static int toExactInt(BigDecimal value, String label) {
        try {
            return value.intValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(label + "必须是整数");
        }
    }

    private static void checkDepth(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("表达式嵌套过深");
        }
    }

    private void skipSpaces() {
        while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) pos++;
    }

    private boolean eat(char expected) {
        if (pos < input.length() && input.charAt(pos) == expected) {
            pos++;
            return true;
        }
        return false;
    }
}
