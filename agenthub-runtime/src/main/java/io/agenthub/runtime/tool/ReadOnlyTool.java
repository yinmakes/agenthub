package io.agenthub.runtime.tool;

import io.agenthub.runtime.policy.RunPolicy;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 只读、多参数的文本工具。所有参数按文本接收并用正则校验，执行体拿到的是 {@code 参数名 → 文本}。
 * HTTP 与 JDBC 工具都基于它装配；需要类型转换的调用方在执行体里自行转换。
 */
public final class ReadOnlyTool {
    private ReadOnlyTool() {}

    public static ToolBinding binding(String name, String description, List<Parameter> parameters, Query query) {
        return binding(name, description, parameters, query, e -> "工具调用失败，请检查连接配置和数据");
    }

    public static ToolBinding binding(String name, String description, List<Parameter> parameters, Query query,
                                      Function<Exception, String> errorMessage) {
        return toolkit -> toolkit.registerAgentTool(new AgentTool() {
            @Override public String getName() { return name; }
            @Override public String getDescription() { return description; }
            @Override public boolean isReadOnly() { return true; }

            @Override
            public Map<String, Object> getParameters() {
                var properties = new LinkedHashMap<String, Object>();
                var required = new ArrayList<String>();
                for (Parameter parameter : parameters) {
                    properties.put(parameter.name(), Map.of("type", "string", "description", parameter.description()));
                    required.add(parameter.name());
                }
                return Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false);
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam call) {
                var input = new LinkedHashMap<String, Object>();
                for (Parameter parameter : parameters) {
                    if (!(call.getInput().get(parameter.name()) instanceof String value)
                            || !parameter.allowedValues().matcher(value).matches()) {
                        return Mono.just(ToolResultBlock.error(parameter.invalidMessage()));
                    }
                    input.put(parameter.name(), value);
                }
                return Mono.fromCallable(() -> ToolResultBlock.text(query.execute(input)).withState(ToolResultState.SUCCESS))
                        .subscribeOn(Schedulers.boundedElastic())
                        .timeout(RunPolicy.TOOL_TIMEOUT)
                        .onErrorResume(e -> Mono.just(ToolResultBlock.error(errorMessage.apply(e instanceof Exception ex ? ex
                                : new Exception(e)))));
            }
        });
    }

    @FunctionalInterface
    public interface Query {
        String execute(Map<String, Object> input) throws Exception;
    }
}
