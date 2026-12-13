package com.bhagwat.scm.multitenancy;

import com.bhagwat.scm.config.TenantContext;
import com.bhagwat.scm.config.TenantIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Keeps each party's copy of a record that concerns several orgs (a contract, an invoice, a dispute): the row written
 * in the current tenant's schema is upserted, same primary key, into each other party's schema.
 *
 * <p>Use the service's primary (tenant-aware) DataSource so the copy runs on the transaction's connection: the
 * original and the copies commit together or not at all. Names are schema-qualified, so the connection's search_path
 * does not matter. Every tenant schema of a service is built by the same migrations, so the columns match.</p>
 *
 * <p>Rules for mirrored tables: keys must be unique across tenants (UUIDs or prefixed ids, never a per-schema
 * sequence), and per-issuer numbering must be unique per issuer, not per table. A copy that already equals the
 * original is not updated, so append-only triggers on unchanged rows do not fire.</p>
 */
@Slf4j
public class TenantMirror {
    private final JdbcTemplate jdbc;
    private final TenantSchemaProvisioner provisioner;
    private final Map<String, List<String[]>> columns = new ConcurrentHashMap<>();
    private final Map<String, List<String>> keys = new ConcurrentHashMap<>();

    /** @param provisioner optional: provisions a target tenant's schema the first time a record is copied to it */
    public TenantMirror(DataSource dataSource, TenantSchemaProvisioner provisioner) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.provisioner = provisioner;
        jdbc.execute(DIRECTORY_DDL);
    }

    /**
     * Which tenants hold a copy of a record: for service calls that name only a record id (a dispute service asking
     * for contract X) and have no caller tenant. It holds keys only, never content.
     */
    private static final String DIRECTORY_DDL = """
            CREATE TABLE IF NOT EXISTS public.tenant_record_index (
                record_table VARCHAR(100) NOT NULL,
                record_key   VARCHAR(300) NOT NULL,
                tenant_id    VARCHAR(100) NOT NULL,
                indexed_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
                CONSTRAINT pk_tenant_record_index PRIMARY KEY (record_table, record_key, tenant_id)
            )
            """;

    /** Records that {@code tenants} hold the record (also done by {@link #copy}). */
    public void index(String table, Map<String, ?> key, Collection<String> tenants) {
        String k = keyString(key);
        for (String t : tenants) {
            String s = TenantIds.normalize(t);
            if (s == null) continue;
            jdbc.update("INSERT INTO public.tenant_record_index (record_table, record_key, tenant_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", table, k, s);
        }
    }

    /** The tenants holding the record, in the order they were indexed. */
    public List<String> holders(String table, Map<String, ?> key) {
        return jdbc.queryForList("SELECT tenant_id FROM public.tenant_record_index WHERE record_table = ? AND record_key = ? ORDER BY indexed_at, tenant_id",
                String.class, table, keyString(key));
    }

    public List<String> holders(String table, Object singleKey) {
        return holders(table, Map.of("k", singleKey));
    }

    private static String keyString(Map<String, ?> key) {
        return key.values().stream().map(String::valueOf).collect(Collectors.joining("|"));
    }

    /**
     * Copies the row of {@code table} identified by {@code key} (primary-key column → value) from the current tenant's
     * schema into each of {@code tenants} (the current tenant and blanks are skipped).
     *
     * @return the number of schemas written
     */
    public int copy(String table, Map<String, ?> key, Collection<String> tenants) {
        String source = currentSchema();
        int n = 0;
        Set<String> written = targets(tenants, source);
        ensure(written);
        n = mirroring(j -> {
            int c = 0;
            for (String target : written) c += copy(j, source, target, table, key);
            return c;
        });
        Set<String> all = new LinkedHashSet<>();
        all.add(source);
        all.addAll(written);
        index(table, key, all);
        return n;
    }

    /** As {@link #copy(String, Map, Collection)} for a single-column key. */
    public int copy(String table, String keyColumn, Object keyValue, Collection<String> tenants) {
        return copy(table, Map.of(keyColumn, keyValue), tenants);
    }

    /** One level of an aggregate's children: rows of {@code table} matching {@code condition}. */
    public record Part(String table, String condition, List<?> args) { }

    /**
     * Makes each target's child rows of an aggregate equal to the current tenant's (a contract's rate lines, their
     * tiers and slabs), so removed lines also disappear from the copy. {@code parts} go parent level first. Target rows
     * are deleted deepest level first, then the source's are inserted parent level first, so foreign keys hold.
     * {@code condition} is SQL on the table's own columns; {@code {schema}} in it stands for the schema being read or
     * written, for subqueries on the parent level ({@code rate_line_id IN (SELECT id FROM {schema}.lines WHERE
     * contract_id = ?)}). Copy the aggregate's root with {@link #copy} first.
     */
    public int replaceChildren(List<Part> parts, Collection<String> tenants) {
        String source = currentSchema();
        Set<String> written = targets(tenants, source);
        ensure(written);
        return mirroring(j -> {
          int n = 0;
          for (String target : written) {
            for (int i = parts.size() - 1; i >= 0; i--) {
                Part p = parts.get(i);
                j.update("DELETE FROM " + q(target) + "." + q(p.table()) + " WHERE " + p.condition().replace("{schema}", q(target)), p.args().toArray());
            }
            for (Part p : parts) {
                List<String[]> cols = columns(source, p.table());
                if (cols.isEmpty()) throw new IllegalStateException("no table " + source + "." + p.table());
                String list = cols.stream().map(c -> q(c[0])).collect(Collectors.joining(", "));
                n += j.update("INSERT INTO " + q(target) + "." + q(p.table()) + " (" + list + ") SELECT " + list + " FROM " + q(source) + "." + q(p.table())
                        + " WHERE " + p.condition().replace("{schema}", q(source)), p.args().toArray());
            }
          }
          return n;
        });
    }

    /** Deletes the row from each of {@code tenants} (the current tenant's own row is the caller's business). */
    public int remove(String table, Map<String, ?> key, Collection<String> tenants) {
        String source = currentSchema();
        Set<String> written = targets(tenants, source);
        return mirroring(j -> {
          int n = 0;
          for (String target : written) {
            List<Object> args = new ArrayList<>(key.values());
            n += j.update("DELETE FROM " + q(target) + "." + q(table) + " WHERE " + where(key.keySet(), null), args.toArray());
            j.update("DELETE FROM public.tenant_record_index WHERE record_table = ? AND record_key = ? AND tenant_id = ?", table, keyString(key), target);
          }
          return n;
        });
    }

    /** Setting the copies' writes carry, so append-only guards can tell replication from a business change. */
    public static final String MIRROR_SETTING = "commart.mirror";

    /**
     * Runs {@code work} on one connection (the transaction's, when there is one) with {@link #MIRROR_SETTING} on.
     * Guard triggers let such writes through: {@code IF current_setting('commart.mirror', true) = 'on' THEN RETURN ...}.
     */
    private int mirroring(java.util.function.ToIntFunction<JdbcTemplate> work) {
        Integer n = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Integer>) con -> {
            JdbcTemplate j = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(con, true));
            j.queryForObject("SELECT set_config('" + MIRROR_SETTING + "', 'on', false)", String.class);
            try {
                return work.applyAsInt(j);
            } finally {
                j.queryForObject("SELECT set_config('" + MIRROR_SETTING + "', 'off', false)", String.class);
            }
        });
        return n == null ? 0 : n;
    }

    private void ensure(Collection<String> targets) {
        if (provisioner != null) for (String t : targets) provisioner.ensure(t);
    }

    private int copy(JdbcTemplate j, String source, String target, String table, Map<String, ?> key) {
        List<String[]> cols = columns(source, table);
        if (cols.isEmpty()) throw new IllegalStateException("no table " + source + "." + table);
        List<String> pk = keys(source, table);
        if (pk.isEmpty()) throw new IllegalStateException(source + "." + table + " has no primary key");
        String list = cols.stream().map(c -> q(c[0])).collect(Collectors.joining(", "));
        List<String[]> nonKey = cols.stream().filter(c -> !pk.contains(c[0])).toList();
        StringBuilder sql = new StringBuilder()
                .append("INSERT INTO ").append(q(target)).append('.').append(q(table)).append(" AS t (").append(list).append(") ")
                .append("SELECT ").append(list).append(" FROM ").append(q(source)).append('.').append(q(table))
                .append(" WHERE ").append(where(key.keySet(), null))
                .append(" ON CONFLICT (").append(pk.stream().map(TenantMirror::q).collect(Collectors.joining(", "))).append(") ");
        if (nonKey.isEmpty()) {
            sql.append("DO NOTHING");
        } else {
            sql.append("DO UPDATE SET ")
               .append(nonKey.stream().map(c -> q(c[0]) + " = EXCLUDED." + q(c[0])).collect(Collectors.joining(", ")))
               .append(" WHERE (").append(nonKey.stream().map(c -> cmp("t", c)).collect(Collectors.joining(", ")))
               .append(") IS DISTINCT FROM (").append(nonKey.stream().map(c -> cmp("EXCLUDED", c)).collect(Collectors.joining(", "))).append(')');
        }
        int n = j.update(sql.toString(), key.values().toArray());
        log.debug("mirror {}.{} {} -> {}: {}", source, table, key, target, n);
        return n;
    }

    private static Set<String> targets(Collection<String> tenants, String source) {
        Set<String> out = new LinkedHashSet<>();
        if (tenants == null) return out;
        for (String t : tenants) {
            String s = TenantIds.normalize(t);
            if (s != null && !s.equals(source)) out.add(s);
        }
        return out;
    }

    private static String currentSchema() {
        String s = TenantIds.normalize(TenantContext.getTenantId());
        if (s == null) throw new IllegalStateException("TenantMirror needs a current tenant");
        return s;
    }

    /** json has no equality operator; compare it as text. */
    private static String cmp(String alias, String[] col) {
        String ref = alias + "." + q(col[0]);
        return "json".equals(col[1]) ? ref + "::text" : ref;
    }

    private static String where(Collection<String> cols, String alias) {
        return cols.stream().map(c -> (alias == null ? "" : alias + ".") + q(c) + " = ?").collect(Collectors.joining(" AND "));
    }

    private List<String[]> columns(String schema, String table) {
        return columns.computeIfAbsent(schema + "." + table, k -> jdbc.query(
                "SELECT column_name, data_type FROM information_schema.columns WHERE table_schema = ? AND table_name = ? "
                        + "AND is_generated = 'NEVER' ORDER BY ordinal_position",
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, schema, table));
    }

    private List<String> keys(String schema, String table) {
        return keys.computeIfAbsent(schema + "." + table, k -> jdbc.queryForList(
                "SELECT a.attname FROM pg_index i JOIN pg_class c ON c.oid = i.indrelid JOIN pg_namespace n ON n.oid = c.relnamespace "
                        + "JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY(i.indkey) "
                        + "WHERE i.indisprimary AND n.nspname = ? AND c.relname = ? ORDER BY array_position(i.indkey, a.attnum)",
                String.class, schema, table));
    }

    static String q(String ident) {
        if (!ident.matches("^[A-Za-z0-9_]+$")) throw new IllegalArgumentException("bad identifier " + ident);
        return '"' + ident + '"';
    }

    /** Ordered key map, for composite keys: {@code TenantMirror.key("a", 1, "b", 2)}. */
    public static Map<String, Object> key(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) m.put(String.valueOf(pairs[i]), pairs[i + 1]);
        return m;
    }
}
