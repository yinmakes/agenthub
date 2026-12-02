package io.agenthub.runtime.tool;

import java.util.regex.Pattern;

/**
 * 只读工具的一个文本参数：模型看到的名称与说明，以及接收前的校验规则。
 */
public record Parameter(String name, String description, Pattern allowedValues, String invalidMessage) {
    public Parameter {
        if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_]{0,31}")) {
            throw new IllegalArgumentException("参数名须为字母开头的字母、数字或下划线");
        }
        if (description == null || description.isBlank() || allowedValues == null || invalidMessage == null) {
            throw new IllegalArgumentException("参数 " + name + " 缺少说明、校验规则或错误提示");
        }
    }
}
