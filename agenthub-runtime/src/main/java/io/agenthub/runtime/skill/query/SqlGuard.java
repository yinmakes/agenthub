package io.agenthub.runtime.skill.query;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 只读 SQL 的词法兜底。技能查询在发布时校验，数据源执行时再校验一次；
 * 真正的只读保证仍由数据库账号权限和只读事务提供。
 */
public final class SqlGuard {
    private static final Pattern LINE_COMMENT = Pattern.compile("--[^\\r\\n]*");
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*[\\s\\S]*?\\*/");
    private static final Pattern STRING_LITERAL = Pattern.compile("'(?:''|[^'])*'");
    private static final Pattern NAMED_PARAM = Pattern.compile("(?<![:\\w]):([a-z][a-z0-9_]*)");
    private static final Pattern READ_ONLY = Pattern.compile("(?is)\\A\\s*(select|with)\\b.*\\z");
    private static final Pattern WRITE_KEYWORD = Pattern.compile(
            "(?i)\\b(insert|update|delete|drop|alter|truncate|create|merge|grant|revoke|copy|call|execute)\\b"
                    + "|(?i)\\breplace\\b(?!\\s*\\()");

    private SqlGuard() {}

    /** 提取 SQL 中引用的命名参数，忽略注释、字符串字面量和 {@code ::type} 转型。 */
    public static Set<String> parameters(String sql) {
        var names = new LinkedHashSet<String>();
        var matcher = NAMED_PARAM.matcher(strip(sql));
        while (matcher.find()) names.add(matcher.group(1));
        return names;
    }

    /** 要求单条 SELECT 或 WITH 语句：不含分号，不以其他关键字开头。 */
    public static void requireReadOnly(String sql) {
        String body = strip(sql);
        if (body.indexOf(';') >= 0) throw new IllegalArgumentException("只读查询不能包含分号");
        if (!READ_ONLY.matcher(body).matches()) throw new IllegalArgumentException("只读查询必须以 SELECT 或 WITH 开始");
        if (WRITE_KEYWORD.matcher(body).find()) throw new IllegalArgumentException("只读查询不能包含写操作或 DDL 语句");
    }

    private static String strip(String sql) {
        String body = BLOCK_COMMENT.matcher(sql).replaceAll(" ");
        body = LINE_COMMENT.matcher(body).replaceAll(" ");
        return STRING_LITERAL.matcher(body).replaceAll("''");
    }
}
