package com.miniagent.config.flyway;

import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 桌面档（H2）专用的 Flyway 执行策略。
 *
 * <p><b>它解决的问题</b>：Flyway 的 {@code baseline-on-migrate} 只对
 * 「库非空且没有历史表」的场景生效；<b>空库</b>上 migrate 会从最小版本起把迁移全跑一遍
 * （实测 Flyway 10.20.1 + H2 2.3.232：配置 baseline-version=8 后，空库仍执行了 V8+V9）。
 * 桌面档的新装机恰好就是空库，而 V1~V8 是 MySQL 方言脚本（V5 的
 * {@code SET @var := / PREPARE} 用户变量在 H2 上直接语法报错）—— 空库直接 migrate 必炸。
 *
 * <p><b>策略</b>：desktop 关闭 Boot 的 FlywayMigrationInitializer，由 Hibernate 先按实体
 * 创建本地基线表；随后 ApplicationRunner 显式 baseline=8 并运行 V9 起的增量迁移。
 * 这个次序既让迁移中的数据回填能看到实体表，也保留 Flyway 专属 outbox/状态表的创建。
 *
 * <p><b>为什么不给 prod 挂这个 bean</b>：prod 面对的是 MySQL，全新部署的空库必须
 * 从 V1 起跑全量建表（prod 是 {@code ddl-auto: validate}，Hibernate 不建表）。
 * baseline=8 对那个场景是错的，所以本类钉死 {@code @Profile("desktop")}。
 *
 * <p><b>失败历史保留</b>：H2 的部分 DDL 会隐式提交。Java/SQL 迁移在建表之后失败，
 * 可能同时留下部分结构和 {@code success=false} 历史；不能假设迁移事务整体回滚。
 * 启动遇到失败历史时保留所有行并中止，要求运维先备份、检查实际结构与数据，再决定
 * 受控恢复方案。自动删除失败行或 repair 会掩盖半完成迁移，因此本配置均不执行。
 */
@Configuration
@Profile("desktop")
public class DesktopFlywayConfig {

    @Bean
    public Flyway desktopFlyway(DataSource dataSource, Environment environment) {
        String[] locations = environment.getProperty("spring.flyway.locations",
                "classpath:db/migration,classpath:com/miniagent/migration").split(",");
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(locations)
                .table(environment.getProperty("spring.flyway.table", "flyway_schema_history"))
                .baselineOnMigrate(environment.getProperty("spring.flyway.baseline-on-migrate", Boolean.class, true))
                .baselineVersion(environment.getProperty("spring.flyway.baseline-version", "8"))
                .outOfOrder(environment.getProperty("spring.flyway.out-of-order", Boolean.class, false))
                .cleanDisabled(environment.getProperty("spring.flyway.clean-disabled", Boolean.class, true))
                .load();
    }

    @DependsOn("entityManagerFactory")
    @Bean(name = "postJpaSchemaMigrationBarrier")
    public InitializingBean desktopFlywayPostJpaInitializer(Flyway flyway, DataSource dataSource) {
        return () -> {
            String historyTable = flyway.getConfiguration().getTable();
            try (Connection connection = dataSource.getConnection()) {
                int failed = failedHistoryCount(connection, historyTable);
                if (failed > 0) throw failedHistoryException(failed, null);
                if (findTableName(connection, historyTable) == null) {
                    // Fresh desktop and legacy stores without a history table share V8 as
                    // the entity-schema baseline; entity tables now exist because this runner
                    // executes only after the EntityManagerFactory has initialized.
                    flyway.baseline();
                }
            } catch (SQLException e) {
                // Inspection is read-only. An inaccessible or nonstandard history
                // cannot authorize a baseline, rerun or implicit repair.
                throw new IllegalStateException("DESKTOP_FLYWAY_HISTORY_INSPECTION_FAILED：无法确认迁移历史；"
                        + "启动中止，历史记录保持不变。请备份并核对数据库状态。", e);
            }
            migrateWithActionableErrors(flyway, dataSource);
        };
    }

    /**
     * 跑 migrate，把"能一眼看出修法"的 Flyway 失败翻译成人话。
     *
     * <p>背景（真实踩过）：源码里把 SQL 迁移改成 Java 迁移后，旧文件仍留在
     * {@code target/classes}（以及已打包的 jar）里 —— Maven 不 clean 就不会删掉被移除的资源。
     * 于是同一条 location 链上出现两个同版本迁移，Flyway 抛
     * {@code Found more than one migration with version 9}，启动直接 code=1。
     * 这条信息藏在几十帧堆栈中间，用户看到的是"客户端启动报错"，很难联想到构建残留。
     */
    private void migrateWithActionableErrors(org.flywaydb.core.Flyway flyway, DataSource dataSource) {
        try {
            flyway.migrate();
        } catch (org.flywaydb.core.api.FlywayException e) {
            // A failed H2 migration can have committed earlier DDL. Preserve its
            // failure row and surface an explicit operator-recovery requirement
            // on the first failure as well as every subsequent startup.
            try (Connection connection = dataSource.getConnection()) {
                int failed = failedHistoryCount(connection, flyway.getConfiguration().getTable());
                if (failed > 0) throw failedHistoryException(failed, e);
            } catch (SQLException inspectionFailure) {
                inspectionFailure.addSuppressed(e);
                throw new IllegalStateException("DESKTOP_FLYWAY_HISTORY_INSPECTION_FAILED：迁移失败后无法确认历史；"
                        + "启动中止，不删除失败记录，也不自动重跑。请备份并核对实际结构与数据。", inspectionFailure);
            }
            String message = String.valueOf(e.getMessage());
            if (message.contains("Found more than one migration with version")) {
                throw new IllegalStateException(
                        "启动中止：同一个版本号上存在多个迁移，几乎总是**构建残留** —— "
                                + "源码里删掉或改名过的迁移文件还留在 target/classes 或已打包的 jar 里。\n"
                                + "修复：先 mvn clean 再重新打包（只 mvn package 不会清掉旧资源）。\n"
                                + "原始错误：" + message, e);
            }
            throw e;
        }
    }

    /** Read-only inspection: a failed row is recovery evidence, never an invitation to retry. */
    private int failedHistoryCount(Connection connection, String historyTable) throws SQLException {
        String table = findTableName(connection, historyTable);
        if (table == null) {
            return 0;
        }
        String successColumn = findColumnName(connection, table, "success");
        if (successColumn == null) {
            throw new SQLException("Flyway history table does not contain its required success column");
        }
        String quote = connection.getMetaData().getIdentifierQuoteString().trim();
        if (quote.isEmpty()) throw new SQLException("Database does not expose an identifier quote");
        String sql = "SELECT COUNT(*) FROM " + quoted(quote, table)
                + " WHERE " + quoted(quote, successColumn) + " = FALSE";
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            if (!rows.next()) throw new SQLException("Flyway failed-history count was not returned");
            return rows.getInt(1);
        }
    }

    private static String quoted(String quote, String identifier) {
        return quote + identifier.replace(quote, quote + quote) + quote;
    }

    private static IllegalStateException failedHistoryException(int failed, Throwable cause) {
        return new IllegalStateException("DESKTOP_FLYWAY_FAILED_MIGRATION：发现 " + failed
                + " 条失败迁移历史，启动中止，所有历史记录保持不变。H2 DDL 可能已经部分提交；"
                + "请先备份，核对失败迁移对应的实际结构、索引与数据，再执行受控人工恢复。"
                + "系统不会自动删除失败记录、repair 或重跑迁移。", cause);
    }

    /** 按名字在当前库里找表（大小写不敏感），返回库里实际存储的名字；找不到返回 null。 */
    private String findTableName(Connection connection, String logicalName) throws SQLException {
        DatabaseMetaData metaData = connection.getMetaData();
        try (ResultSet rs = metaData.getTables(
                connection.getCatalog(), connection.getSchema(), "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                String schema = rs.getString("TABLE_SCHEM");
                if (schema != null && schema.equalsIgnoreCase("information_schema")) {
                    continue;
                }
                String name = rs.getString("TABLE_NAME");
                if (name.equalsIgnoreCase(logicalName)) {
                    return name;
                }
            }
        }
        return null;
    }

    /** 按名字在指定表上找列（大小写不敏感），返回库里实际存储的列名；找不到返回 null。 */
    private String findColumnName(Connection connection, String tableName, String logicalName) throws SQLException {
        DatabaseMetaData metaData = connection.getMetaData();
        try (ResultSet rs = metaData.getColumns(
                connection.getCatalog(), connection.getSchema(), tableName, "%")) {
            while (rs.next()) {
                String name = rs.getString("COLUMN_NAME");
                if (name != null && name.equalsIgnoreCase(logicalName)) {
                    return name;
                }
            }
        }
        return null;
    }
}
