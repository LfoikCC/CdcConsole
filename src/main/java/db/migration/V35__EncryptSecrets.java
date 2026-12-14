package db.migration;

import com.cdcplatform.config.SecretCipher;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 把存量凭证一次性加密回填。
 *
 * <p>涉及 5 个字段：数据源口令、SMTP 密码、全局模型 API Key、联网搜索 Key、每个模型的 API Key。
 *
 * <p>用 Java 迁移而不是 SQL：加密逻辑必须与运行时完全一致（同一份 {@link SecretCipher}），
 * 在 SQL 里重写一遍 AES-GCM 既不可读也容易错。
 *
 * <p>幂等：已经带 {@code enc:v1:} 前缀的值跳过。Flyway 只会跑一次，但如果有人手工重跑，
 * 也不会把密文再加密一层。
 */
public class V35__EncryptSecrets extends BaseJavaMigration {

    /** 表名、主键列、要加密的列。 */
    private static final List<String[]> TARGETS = List.of(
            new String[]{"cdc_account", "id", "password"},
            new String[]{"mail_config", "id", "password"},
            new String[]{"agent_config", "id", "api_key"},
            new String[]{"agent_config", "id", "search_api_key"},
            new String[]{"agent_model", "id", "api_key"}
    );

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        // 先确认密钥可用：宁可迁移失败，也不要留下「一半明文一半密文」的库
        SecretCipher.key();

        int total = 0;
        for (String[] target : TARGETS) {
            String table = target[0];
            String idColumn = target[1];
            String secretColumn = target[2];
            if (!columnExists(connection, table, secretColumn)) continue;

            List<Object[]> pending = new ArrayList<>();
            String select = "SELECT " + idColumn + ", " + secretColumn + " FROM " + table
                    + " WHERE " + secretColumn + " IS NOT NULL AND " + secretColumn + " <> ''";
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery(select)) {
                while (rows.next()) {
                    String stored = rows.getString(2);
                    if (stored == null || stored.isEmpty() || SecretCipher.isEncrypted(stored)) continue;
                    pending.add(new Object[]{rows.getObject(1), stored});
                }
            }
            if (pending.isEmpty()) continue;

            String update = "UPDATE " + table + " SET " + secretColumn + " = ? WHERE " + idColumn + " = ?";
            try (PreparedStatement statement = connection.prepareStatement(update)) {
                for (Object[] row : pending) {
                    statement.setString(1, SecretCipher.encrypt((String) row[1]));
                    statement.setObject(2, row[0]);
                    statement.addBatch();
                }
                statement.executeBatch();
            }
            total += pending.size();
        }
        if (total > 0) {
            System.out.println("[V35] 已加密回填 " + total + " 条凭证");
        }
    }

    private boolean columnExists(Connection connection, String table, String column) {
        try (ResultSet columns = connection.getMetaData().getColumns(null, null, table.toUpperCase(), column.toUpperCase())) {
            return columns.next();
        } catch (Exception e) {
            return false;
        }
    }
}
