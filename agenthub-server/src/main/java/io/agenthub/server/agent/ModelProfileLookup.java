package io.agenthub.server.agent;

/** 校验智能体指定的模型配置是否存在；实现由 {@code config} 包装配，避免跨包耦合。 */
@FunctionalInterface
public interface ModelProfileLookup {
    boolean exists(String profileId);
}
