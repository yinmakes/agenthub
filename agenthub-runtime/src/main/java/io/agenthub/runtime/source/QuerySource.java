package io.agenthub.runtime.source;

import java.util.List;
import java.util.Map;

/**
 * 一个可查询的数据源。能力层负责“连到哪个库”，本接口负责“怎样安全地查”。
 * 实现必须保证：单条只读语句、受控超时与行数上限；凭据不经过本接口暴露。
 */
public interface QuerySource {
    /** 执行带命名参数的只读查询，返回最多若干行。 */
    List<Map<String, Object>> query(String sql, Map<String, Object> params);

    /** 当前账号可见的业务表：schema、name、type。 */
    List<Map<String, Object>> tables();

    /** 某张表的列：name、type。参数可写 {@code table} 或 {@code schema.table}。 */
    List<Map<String, Object>> columns(String table);

    /** 给模型看的一句话描述，例如数据库产品和库名。 */
    String describe();
}
