package io.agenthub.server.plugin.connections;

import io.agenthub.runtime.tool.Parameter;
import java.util.regex.Pattern;

/** 内置演示工具共用的"采油站编号"参数。 */
final class Parameters {
    static final Parameter STATION = new Parameter("station", "采油站编号，例如 ST-001",
            Pattern.compile("[A-Za-z0-9_-]{1,32}"), "缺少有效的采油站编号");

    private Parameters() {}
}
