package com.company.chatbot;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Test helper: content fingerprints of tables and a normalised description of a schema (H2 INFORMATION_SCHEMA). */
public final class DbFingerprint {

    public static final List<String> APP_TABLES = List.of("USAGE_RECORD", "CONVERSATION", "CHAT_MESSAGE", "KNOWLEDGE_CHUNK");
    /** Every table the application owns (V1 tables plus later migrations), compared by the schema drift test. */
    public static final List<String> SCHEMA_TABLES = List.of("USAGE_RECORD", "CONVERSATION", "CHAT_MESSAGE", "KNOWLEDGE_CHUNK",
            "EVAL_RUN", "EVAL_RESULT", "APP_USER", "USER_SESSION");

    private DbFingerprint() { }

    public record TableState(long rows, String digest) { }

    /**
     * Row count and SHA-256 over the non-null "column=value" pairs of every row, ordered by the first column (the
     * primary key). NULLs are skipped so a migration that only adds nullable columns leaves the digest unchanged,
     * while any change to existing data (including a value becoming NULL) still changes it.
     */
    public static TableState table(Connection c, String table) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long rows = 0;
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT * FROM \"" + table + "\" ORDER BY 1")) {
            int cols = r.getMetaData().getColumnCount();
            while (r.next()) {
                rows++;
                for (int i = 1; i <= cols; i++) {
                    Object o = r.getObject(i);
                    if (o == null) {
                        continue;
                    }
                    md.update(r.getMetaData().getColumnName(i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    md.update((byte) '=');
                    String v = o instanceof byte[] b ? HexFormat.of().formatHex(b)
                            : o instanceof java.sql.Blob blob ? HexFormat.of().formatHex(blob.getBytes(1, (int) blob.length()))
                            : String.valueOf(o);
                    md.update(v.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    md.update((byte) 0x1f);
                }
            }
        }
        return new TableState(rows, HexFormat.of().formatHex(md.digest()));
    }

    public static Map<String, TableState> tables(Connection c, List<String> tables) throws Exception {
        Map<String, TableState> out = new LinkedHashMap<>();
        for (String t : tables) {
            out.put(t, table(c, t));
        }
        return out;
    }

    /**
     * Columns (type, length, precision, nullability, identity), ENUM values, primary keys and secondary indexes of the
     * application tables. Generated constraint names are ignored; index names are compared.
     */
    public static List<String> schema(Connection c) throws SQLException {
        List<String> out = new ArrayList<>();
        String apps = "('" + String.join("','", SCHEMA_TABLES) + "')";
        query(c, out, "SELECT 'COL ' || TABLE_NAME || '.' || COLUMN_NAME || ' ' || DATA_TYPE || ' len=' || COALESCE(CHARACTER_MAXIMUM_LENGTH, -1)"
                + " || ' prec=' || COALESCE(NUMERIC_PRECISION, -1) || ' null=' || IS_NULLABLE || ' identity=' || IS_IDENTITY"
                + " FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME IN " + apps);
        query(c, out, "SELECT 'ENUM ' || c.TABLE_NAME || '.' || c.COLUMN_NAME || ' ' || e.VALUE_ORDINAL || '=' || e.VALUE_NAME"
                + " FROM INFORMATION_SCHEMA.COLUMNS c JOIN INFORMATION_SCHEMA.ENUM_VALUES e ON e.OBJECT_SCHEMA = c.TABLE_SCHEMA"
                + " AND e.OBJECT_NAME = c.TABLE_NAME AND e.ENUM_IDENTIFIER = c.DTD_IDENTIFIER"
                + " WHERE c.TABLE_SCHEMA = 'PUBLIC' AND c.TABLE_NAME IN " + apps);
        query(c, out, "SELECT CASE WHEN i.INDEX_TYPE_NAME = 'PRIMARY KEY' THEN 'PK ' ELSE 'INDEX ' || i.INDEX_NAME || ' ' || i.INDEX_TYPE_NAME || ' ' END"
                + " || i.TABLE_NAME || '(' || LISTAGG(ic.COLUMN_NAME, ',') WITHIN GROUP (ORDER BY ic.ORDINAL_POSITION) || ')'"
                + " FROM INFORMATION_SCHEMA.INDEXES i JOIN INFORMATION_SCHEMA.INDEX_COLUMNS ic ON ic.INDEX_SCHEMA = i.INDEX_SCHEMA"
                + " AND ic.INDEX_NAME = i.INDEX_NAME WHERE i.TABLE_SCHEMA = 'PUBLIC' AND i.TABLE_NAME IN " + apps
                + " GROUP BY i.INDEX_NAME, i.INDEX_TYPE_NAME, i.TABLE_NAME");
        // H2 names the index behind a UNIQUE constraint "<constraint>_INDEX_<generated>"; compare the given part only
        out.replaceAll(s -> s.replaceAll("^(INDEX \\S+?)_INDEX_[0-9A-F]+ ", "$1 "));
        out.sort(String::compareTo);
        return out;
    }

    private static void query(Connection c, List<String> out, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) {
                out.add(r.getString(1));
            }
        }
    }
}
