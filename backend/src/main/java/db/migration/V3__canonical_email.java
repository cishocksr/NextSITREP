package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.SQLException;
import java.util.Locale;

/** Freeze V3 normalization here so a future application policy cannot change a replay. */
public class V3__canonical_email extends BaseJavaMigration {
    private static final String PREFLIGHT = """
                    select email, lower(trim(email)), count(*) over (partition by lower(trim(email)))
                    from users
                    """;
    private static final String NORMALIZE = "update users set email=lower(trim(email)) where email<>lower(trim(email))";
    private static final String CONSTRAINT = """
                    alter table users add constraint ck_users_canonical_email
                    check (email=lower(trim(email)) and length(email)>0 and not regexp_like(email, '[\\s]'))
                    """;

    @Override
    public Integer getChecksum() {
        // Include SQL and the versioned Java normalization policy, independent of compiler bytecode.
        return java.util.Objects.hash("v3-strip-root-lower-255-no-whitespace", PREFLIGHT, NORMALIZE, CONSTRAINT);
    }

    @Override
    public void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        try (var sql = connection.createStatement()) {
            if ("PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
                sql.execute("lock table users in share row exclusive mode");
            }
            try (var rows = sql.executeQuery(PREFLIGHT)) {
                while (rows.next()) {
                    String key = rows.getString(1).strip().toLowerCase(Locale.ROOT);
                    if (key.codePoints().anyMatch(Character::isWhitespace) || key.isBlank() || key.length() > 255 || !key.equals(rows.getString(2))
                            || rows.getLong(3) != 1) {
                        throw new SQLException("Email collision or incompatible identity. Owner review required.");
                    }
                }
            }
            sql.executeUpdate(NORMALIZE);
            sql.execute(CONSTRAINT);
        }
    }
}
