package io.agenthub.server.config;

import io.agenthub.runtime.skill.SkillPack;
import io.agenthub.server.agent.AgentService.Agent;
import io.agenthub.server.eval.EvalService;
import io.agenthub.server.eval.EvalService.Assertions;
import io.agenthub.server.eval.EvalService.EvalCase;
import io.agenthub.server.eval.EvalService.EvalSuite;
import io.agenthub.server.plugin.CapabilityService.Capability;
import io.agenthub.server.plugin.CapabilityService;
import io.agenthub.server.plugin.connections.JdbcConnections;
import io.agenthub.server.skill.SkillService.Draft;
import io.agenthub.server.skill.SkillService.Release;
import io.agenthub.server.storage.Catalog;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import static io.agenthub.server.agent.AgentService.AGENTS;
import static io.agenthub.server.plugin.CapabilityService.CAPABILITIES;
import static io.agenthub.server.skill.SkillService.DRAFTS;
import static io.agenthub.server.skill.SkillService.RELEASES;

/** 预置的演示数据。只在记录不存在时写入，不覆盖用户已修改的内容。 */
@Component
class DemoCatalog implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(DemoCatalog.class);
    private static final String SQL_DEMO_ID = "production-sql-demo";
    private static final String ANALYTICS_DEMO_ID = "data-qa-charts-demo";
    private static final String COORDINATOR_DEMO_ID = "enterprise-coordinator-demo";
    private final Catalog catalog;
    private final boolean enabled;

    DemoCatalog(Catalog catalog, @Value("${agenthub.demo.enabled:true}") boolean enabled) {
        this.catalog = catalog;
        this.enabled = enabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            LOG.info("Demo data seeding disabled (agenthub.demo.enabled=false)");
            return;
        }
        seedLegacyDemo();
        seedDataSourceDemo();
        seedAnalyticsDemo();
        seedCoordinatorDemo();
        seedEvalDemo();
    }

    /** 旧版演示：单参数 SQL 模板能力。保留给已有数据，新技能请用数据源 + 查询定义。 */
    private void seedLegacyDemo() {
        catalog.seed(CAPABILITIES, "preview_report", Capability.plain("preview_report",
                "获取生产报表预览结构", CapabilityService.Kind.HTTP, "demo", "/api/demo/report"));
        catalog.seed(CAPABILITIES, "production_by_station", Capability.plain("production_by_station",
                "根据站点编号查询产量", CapabilityService.Kind.JDBC, "demo", "production-by-station"));
        var pack = new SkillPack("""
                ---
                name: production-report
                description: 查询采油站产量并生成生产报表预览。
                ---
                # 生产报表
                1. 使用 production_by_station 查询产量。
                2. 使用 preview_report 读取报表字段。
                3. 列出站号、产量和数据来源；缺失数据应明确报告。
                """, Map.of());
        catalog.seed(DRAFTS, pack.name(), new Draft(pack.name(), pack));
        var release = new Release("production-report-v1", pack.name(), pack, Instant.now().toString());
        catalog.seed(RELEASES, release.id(), release);
        catalog.seed(AGENTS, "production-demo", new Agent("production-demo", "生产报表助手", "根据已授权工具和技能生成生产报表。",
                release.id(), List.of("production_by_station", "preview_report"), List.of(), "",
                "按站号查询单站产量并调用业务接口获取生产报表预览结构。", List.of()));
    }

    /** 新版演示：数据源能力 + 技能包携带查询定义。 */
    private void seedDataSourceDemo() {
        catalog.seed(CAPABILITIES, "production_db", Capability.plain("production_db", "演示生产库（数据源）",
                CapabilityService.Kind.JDBC, "demo", JdbcConnections.DATASOURCE));
        var pack = new SkillPack("""
                ---
                name: station-production
                description: 查询采油站日产量。查询定义随技能包发布，运行时绑定到 Agent 授权的数据源。
                ---
                # 采油站产量
                1. 按站号查询用 production_by_station；需要全部站点用 all_stations。
                2. 需要了解库里还有哪些表时，可用 db_list_tables 与 db_describe_table。
                3. 列出站号和产量；查询无结果时明确说明。
                """, Map.of(
                "queries/queries.yaml", """
                        queries:
                          production_by_station:
                            description: 按采油站编号查询日产量
                            params:
                              station:
                                description: 采油站编号，例如 ST-001
                                pattern: "[A-Za-z0-9_-]{1,32}"
                          all_stations:
                            description: 列出所有采油站及日产量
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/production_by_station.sql", """
                        SELECT station, production_tons FROM production WHERE station = :station
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/all_stations.sql", """
                        SELECT station, production_tons FROM production ORDER BY station
                        """.getBytes(StandardCharsets.UTF_8)));
        catalog.seed(DRAFTS, pack.name(), new Draft(pack.name(), pack));
        var release = new Release("station-production-v1", pack.name(), pack, Instant.now().toString());
        catalog.seed(RELEASES, release.id(), release);
        catalog.seed(AGENTS, SQL_DEMO_ID, new Agent(SQL_DEMO_ID, "产量查询助手（数据源版）",
                "使用技能定义的查询工具回答产量问题，不要自行猜测数据。", release.id(), List.of("production_db")));
    }

    /** 端到端问数与图表分析演示：只读 SQL 查询 → 精确指标统计 → 图表块输出 → 前端原生 SVG 渲染。 */
    private void seedAnalyticsDemo() {
        var pack = new SkillPack("""
                ---
                name: data-qa-charts
                description: 自然语言问数、指标精确计算并生成柱状图/折线图/饼图分析报告。
                ---
                # 问数与图表分析

                你是一名严谨的数据分析助手，必须基于只读数据库查询到的真实数据回答，严禁编造数字。

                ## 可用查询工具
                1. `station_summary`：按采油站汇总近 7 天总产量、目标产量、达成率（%）与总停机时长。
                2. `daily_trend`：按日期汇总全厂每日总产量与目标产量趋势。
                3. `region_breakdown`：按片区汇总总产量、站点数与平均单站产量。
                4. `station_daily_detail`：按 `station` 参数（如 `ST-002`）查询单站每日产量与停机明细。

                ## 标准分析步骤
                1. 先调用合适的查询工具获取真实数据；涉及日期口径时可用 `util_current_time` / `util_date_range`。
                2. 需要总量、均值、占比或增幅时，调用 `util_table_stats` 或 `util_calculate` 精确计算，不要心算。
                3. 需要可视化展示时，调用 `util_render_chart`：
                   - 站点对比 / 排名优先用 `bar`；
                   - 每日趋势优先用 `line`；
                   - 片区占比优先用 `pie`。
                4. 在最终回答中：
                   - 先用 2~3 句给出核心结论与异常点（如停机偏高或未达标站点）；
                   - **原样输出** `util_render_chart` 返回的 ```` ```chart ... ``` ```` 代码块（前端会自动渲染为交互式图表）；
                   - 附上简洁的 Markdown 数据表，必要时提醒可导出 CSV。
                """, Map.of(
                "queries/queries.yaml", """
                        queries:
                          station_summary:
                            description: 按采油站汇总近 7 天总产量、目标产量、达成率（%）和停机时长
                          daily_trend:
                            description: 按日期汇总全厂每日实际总产量与目标产量趋势
                          region_breakdown:
                            description: 按片区汇总近 7 天总产量、站点数和平均单站产量
                          station_daily_detail:
                            description: 按采油站编号查询每日产量、目标和停机明细
                            params:
                              station:
                                description: 采油站编号，例如 ST-001
                                pattern: "[A-Za-z0-9_-]{1,32}"
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/station_summary.sql", """
                        SELECT station,
                               region,
                               SUM(production_tons) AS total_tons,
                               SUM(target_tons) AS target_tons,
                               ROUND(SUM(production_tons) * 100.0 / SUM(target_tons), 2) AS achievement_pct,
                               SUM(downtime_hours) AS total_downtime_hours
                        FROM daily_production
                        GROUP BY station, region
                        ORDER BY total_tons DESC
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/daily_trend.sql", """
                        SELECT CAST(report_date AS VARCHAR(10)) AS report_date,
                               SUM(production_tons) AS total_tons,
                               SUM(target_tons) AS target_tons
                        FROM daily_production
                        GROUP BY report_date
                        ORDER BY report_date
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/region_breakdown.sql", """
                        SELECT region,
                               COUNT(DISTINCT station) AS station_count,
                               SUM(production_tons) AS total_tons,
                               ROUND(SUM(production_tons) / COUNT(DISTINCT station), 2) AS avg_station_tons
                        FROM daily_production
                        GROUP BY region
                        ORDER BY total_tons DESC
                        """.getBytes(StandardCharsets.UTF_8),
                "queries/station_daily_detail.sql", """
                        SELECT CAST(report_date AS VARCHAR(10)) AS report_date,
                               station,
                               region,
                               production_tons,
                               target_tons,
                               downtime_hours
                        FROM daily_production
                        WHERE station = :station
                        ORDER BY report_date
                        """.getBytes(StandardCharsets.UTF_8)));
        catalog.seed(DRAFTS, pack.name(), new Draft(pack.name(), pack));
        var release = new Release("data-qa-charts-v1", pack.name(), pack, Instant.now().toString());
        catalog.seed(RELEASES, release.id(), release);
        catalog.seed(AGENTS, ANALYTICS_DEMO_ID, new Agent(
                ANALYTICS_DEMO_ID,
                "问数与图表分析助手",
                "基于只读生产明细表回答问数问题，使用内置统计工具精确核算指标，并调用 util_render_chart 生成可在前端直接渲染的交互式图表块（```chart ... ```）。严禁编造未查询的数据。",
                release.id(),
                List.of("production_db"),
                List.of("datetime", "calculator", "export"),
                "",
                "按采油站/片区/日期查询生产数据，进行精确指标统计并生成柱状图、折线图、饼图。",
                List.of()));
    }

    /** 多 Agent 总控演示：按问题实时委派问数图表专家与生产报表接口专家协同完成任务。 */
    private void seedCoordinatorDemo() {
        var pack = new SkillPack("""
                ---
                name: enterprise-coordinator
                description: 综合运营总控技能，按业务问题实时调度领域专家并整合输出。
                ---
                # 综合运营总控

                你是一名企业运营总控助手，负责理解用户跨领域需求并按需委派给已授权的领域专家工具：

                1. 需要产量汇总、趋势对比、片区占比、统计分析或可视化图表时，委派给问数与图表分析助手。
                2. 需要查询单站实时报表数据或业务接口报表预览结构时，委派给生产报表助手。
                3. 多个专家互不依赖时，可在同一轮并行调用多个委派工具。
                4. 汇总答复时保持结论清晰，严禁篡改专家返回的数字，并**原样保留**专家返回的 ```` ```chart ... ``` ```` 图表块。
                """, Map.of());
        catalog.seed(DRAFTS, pack.name(), new Draft(pack.name(), pack));
        var release = new Release("enterprise-coordinator-v1", pack.name(), pack, Instant.now().toString());
        catalog.seed(RELEASES, release.id(), release);
        catalog.seed(AGENTS, COORDINATOR_DEMO_ID, new Agent(
                COORDINATOR_DEMO_ID,
                "综合运营总控助手",
                "你是统一入口总控助手。根据用户问题实时判断需要调用哪些领域专家（支持单专家或并行多专家委派），汇总各专家结论并原样保留已生成的交互式图表块。",
                release.id(),
                List.of(),
                List.of("datetime"),
                "",
                "统一入口总控助手，按业务问题实时调度问数图表专家与生产报表接口专家。",
                List.of(ANALYTICS_DEMO_ID, "production-demo")));
    }

    private void seedEvalDemo() {
        var suite = new EvalSuite("station-production-regression", "采油站产量基础回归集",
                "验证预置生产报表与数据源查询技能的核心调用与输出口径。",
                "production-demo",
                List.of(
                        new EvalCase("st-001", "ST-001 产量与报表结构", "生成 ST-001 生产报表",
                                new Assertions(List.of("production_by_station", "preview_report"), List.of(),
                                        List.of("128.50"), List.of(), true, null, null)),
                        new EvalCase("st-002", "ST-002 产量与报表结构", "生成 ST-002 生产报表",
                                new Assertions(List.of("production_by_station"), List.of(),
                                        List.of("95.75"), List.of(), true, null, null))));
        catalog.seed(EvalService.SUITES, suite.id(), suite);
    }
}
