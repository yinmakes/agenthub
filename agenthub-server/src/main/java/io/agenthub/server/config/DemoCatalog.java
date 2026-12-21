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
    private static final String SQL_DEMO_ID = "production-sql-demo";
    private final Catalog catalog;

    DemoCatalog(Catalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public void run(ApplicationArguments args) {
        seedLegacyDemo();
        seedDataSourceDemo();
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
                release.id(), List.of("production_by_station", "preview_report")));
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
