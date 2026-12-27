package jp.co.translacat.domain.accountbook.lifecycle;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

/** 同一凍結帳簿の比較を担当する。比較値は呼出し元のトランザクションの外へ出さない。 */
final class ReplicaCloseScope {
    private static final List<Projection> SCOPE = load();
    private static final String VERSION = "replica-close-v1";
    private final JdbcTemplate jdbc;

    ReplicaCloseScope(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 許可された 10 表のみを同一の UTC・ロック下で比較する。形状不明は null として保留する。 */
    byte[] tag(byte[] key, String generation, UUID operation, long owner, long book,
            UUID ticket, Instant requested, Instant expires) {
        Boolean utc = jdbc.queryForObject("SELECT @@session.time_zone IN ('UTC','+00:00')", Boolean.class);
        if (!Boolean.TRUE.equals(utc)) {
            return null;
        }
        Mac mac = start(key);
        line(mac, VERSION + ":" + generation + ":" + operation + ":" + owner + ":" + book + ":"
                + ticket + ":" + requested.getEpochSecond() + "." + requested.getNano()
                + ":" + expires.getEpochSecond() + "." + expires.getNano());
        try {
            for (Projection projection : SCOPE) {
                List<String> types = shape(projection);
                if (types == null) {
                    return null;
                }
                line(mac, projection.table());
                line(mac, String.join(",", types));
                jdbc.query(projection.select(), (RowCallbackHandler) row -> {
                    String tag = row.getString(1);
                    if (tag == null || !tag.matches("[0-9a-f]{64}")) {
                        throw new InvalidScope();
                    }
                    line(mac, tag);
                }, book);
                line(mac, ".");
            }
        } catch (InvalidScope invalid) {
            return null;
        }
        return mac.doFinal();
    }

    // 追加列・欠落・フラグ型の逸脱を拒否する。DECIMAL の意味を型変更で失わせない。
    private List<String> shape(Projection projection) {
        var actual = new HashMap<String, String>();
        boolean[] valid = {true};
        jdbc.query("""
                SELECT COLUMN_NAME,COLUMN_TYPE,DATA_TYPE FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?
                """, (RowCallbackHandler) row -> {
                    String name = row.getString("COLUMN_NAME");
                    String type = row.getString("COLUMN_TYPE");
                    String dataType = row.getString("DATA_TYPE");
                    actual.put(name, projection.flags().contains(name) ? "flag01" : type);
                    if (projection.flags().contains(name) && !Set.of("bit(1)", "tinyint(1)").contains(type)) {
                        valid[0] = false;
                    }
                    if ("decimal".equals(dataType)) {
                        String required = "exchange_rate".equals(name) ? "decimal(38,18)" : "decimal(28,8)";
                        valid[0] &= required.equals(type);
                    }
                }, projection.table());
        return valid[0] && actual.keySet().equals(Set.copyOf(projection.columns()))
                ? projection.columns().stream().map(actual::get).toList() : null;
    }

    // 既存版と同じ仕切り文字で、順序・SQL NULL・空値を区別する。
    private static void line(Mac mac, String value) {
        mac.update(value.getBytes(StandardCharsets.UTF_8));
        mac.update((byte) '\n');
    }

    private static Mac start(byte[] key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac;
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("Replica comparison unavailable", unavailable);
        }
    }

    // 固定の製品リソースからのみ識別子を読み取る。通信項目は SQL 識別子にしない。
    private static List<Projection> load() {
        var raw = Objects.requireNonNull(ReplicaCloseScope.class.getResourceAsStream("/replica-scope-v1.tsv"));
        try (var reader = new BufferedReader(new InputStreamReader(raw, StandardCharsets.UTF_8))) {
            List<Projection> output = new ArrayList<>();
            for (String row; (row = reader.readLine()) != null;) {
                String[] fields = row.split("\\t", -1);
                if (fields.length != 4) {
                    throw new IllegalStateException("Invalid replica projection");
                }
                List<String> columns = List.of(fields[2].split(","));
                Set<String> flags = fields[3].isEmpty() ? Set.of() : Set.of(fields[3].split(","));
                output.add(new Projection(fields[0], columns, flags, select(fields[0], fields[1], columns, flags)));
            }
            if (output.size() != 10) {
                throw new IllegalStateException("Incomplete replica projection");
            }
            return List.copyOf(output);
        } catch (IOException unavailable) {
            throw new IllegalStateException("Replica projection unavailable", unavailable);
        }
    }

    private static String select(String table, String scope, List<String> columns, Set<String> flags) {
        StringBuilder sql = new StringBuilder("SELECT ");
        List<String> cells = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        for (String name : columns) {
            String col = identifier(name);
            String typed = flags.contains(name) ? "CAST(CAST(" + col + " AS UNSIGNED) AS CHAR)"
                    : "CAST(" + col + " AS BINARY)";
            if (flags.contains(name)) {
                invalid.add("(" + col + " IS NOT NULL AND CAST(" + col + " AS UNSIGNED) NOT IN (0,1))");
            }
            cells.add("CASE WHEN " + col + " IS NULL THEN 'n' ELSE CONCAT('v',HEX(" + typed + ")) END");
        }
        if (!invalid.isEmpty()) {
            sql.append("CASE WHEN ").append(String.join(" OR ", invalid)).append(" THEN NULL ELSE ");
        }
        sql.append("SHA2(CONCAT_WS(':',").append(String.join(",", cells)).append("),256)");
        if (!invalid.isEmpty()) {
            sql.append(" END");
        }
        return sql.append(" FROM ").append(identifier(table)).append(" WHERE ").append(identifier(scope))
                .append("=? ORDER BY CAST(id AS BINARY) FOR SHARE").toString();
    }

    private static String identifier(String value) {
        if (!value.matches("[a-z0-9_]+")) {
            throw new IllegalStateException("Invalid replica projection identifier");
        }
        return "`" + value + "`";
    }

    static byte[] decodeTag(String tag) {
        if (tag == null || !tag.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid replica tag");
        }
        return HexFormat.of().parseHex(tag);
    }

    private record Projection(String table, List<String> columns, Set<String> flags, String select) {}
    private static final class InvalidScope extends RuntimeException {}
}
