package com.bhagwat.scm.config;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The one rule that turns a tenant id (Keycloak {@code tenantId}, userService {@code organizations.tenant_id}) into the
 * schema name every service uses: lower case, {@code -} replaced by {@code _}. {@code tenant-e95d7e16} and
 * {@code tenant_e95d7e16} are the same tenant. Anything else (quotes, dots, spaces) is not a tenant.
 */
public final class TenantIds {
    private static final Pattern SCHEMA = Pattern.compile("^[a-z0-9_]{1,63}$");

    private TenantIds() { }

    /** The schema name for {@code tenantId}, or {@code null} when it cannot be one. */
    public static String normalize(String tenantId) {
        if (tenantId == null) return null;
        String s = tenantId.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return SCHEMA.matcher(s).matches() ? s : null;
    }

    /** As {@link #normalize}, failing on an id that cannot be a schema. */
    public static String require(String tenantId) {
        String s = normalize(tenantId);
        if (s == null) throw new IllegalArgumentException("not a tenant id: '" + tenantId + "'");
        return s;
    }
}
