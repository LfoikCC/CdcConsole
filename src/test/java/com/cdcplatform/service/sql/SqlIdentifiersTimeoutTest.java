package com.cdcplatform.service.sql;

import com.cdcplatform.model.Types.DatabaseType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 直连连接串的超时补齐：坏数据源必须能快速失败，不能长期占住请求线程。 */
class SqlIdentifiersTimeoutTest {

    @Test
    void configurableTimeoutsAreApplied() {
        String mysql = SqlIdentifiers.withTimeouts(
                "jdbc:mysql://db:3306/x?useSSL=false", DatabaseType.MYSQL, 5000, 30000);
        assertThat(mysql).contains("connectTimeout=5000").contains("socketTimeout=30000");

        String sqlServer = SqlIdentifiers.withTimeouts(
                "jdbc:sqlserver://db:1433;encrypt=true", DatabaseType.SQLSERVER, 5000, 30000);
        // SQLServer 的 loginTimeout 单位是秒，socketTimeout 仍是毫秒
        assertThat(sqlServer).contains("loginTimeout=5").contains("socketTimeout=30000");
    }

    @Test
    void defaultsKeepLongerSocketForDataFlows() {
        // 数据流的大批量查询沿用原来的 120 秒 socket，避免误杀慢 ETL
        String mysql = SqlIdentifiers.withTimeouts("jdbc:mysql://db:3306/x", DatabaseType.MYSQL);
        assertThat(mysql).contains("connectTimeout=10000").contains("socketTimeout=120000");
    }

    @Test
    void appendingIsIdempotent() {
        String once = SqlIdentifiers.withTimeouts(
                "jdbc:mysql://db:3306/x", DatabaseType.MYSQL, 5000, 30000);
        String twice = SqlIdentifiers.withTimeouts(once, DatabaseType.MYSQL, 9000, 90000);
        assertThat(twice).isEqualTo(once);
        assertThat(twice).doesNotContain("9000").doesNotContain("90000");
    }

    @Test
    void nullAndUnknownTypesPassThrough() {
        assertThat(SqlIdentifiers.withTimeouts(null, DatabaseType.MYSQL)).isNull();
        assertThat(SqlIdentifiers.withTimeouts("jdbc:other://db/x", DatabaseType.MYSQL))
                .isEqualTo("jdbc:other://db/x");
    }
}
