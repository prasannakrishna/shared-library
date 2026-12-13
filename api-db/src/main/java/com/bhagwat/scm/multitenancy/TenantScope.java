package com.bhagwat.scm.multitenancy;

import com.bhagwat.scm.config.TenantContext;
import com.bhagwat.scm.config.TenantIds;
import lombok.extern.slf4j.Slf4j;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Runs work as a tenant, for Kafka listeners, scheduled jobs and calls that act for another party, and puts the
 * caller's tenant back afterwards. A connection takes its schema when it is opened, so start the transaction inside
 * the scope ({@code TenantScope.call(t, () -> tx.execute(...))}), not around it.
 */
@Slf4j
public final class TenantScope {
    private TenantScope() { }

    public static <T> T call(String tenantId, Supplier<T> work) {
        String schema = TenantIds.require(tenantId);
        String previous = TenantContext.getTenantId();
        try {
            TenantContext.setTenantId(schema);
            return work.get();
        } finally {
            if (previous != null) TenantContext.setTenantId(previous); else TenantContext.clear();
        }
    }

    public static void run(String tenantId, Runnable work) {
        call(tenantId, () -> { work.run(); return null; });
    }

    /** As {@link #call}, provisioning the tenant's schema first when needed. */
    public static <T> T call(TenantSchemaProvisioner provisioner, String tenantId, Supplier<T> work) {
        if (provisioner != null) provisioner.ensure(tenantId);
        return call(tenantId, work);
    }

    /**
     * Runs {@code work} once per provisioned tenant (scheduled jobs). One tenant's failure is logged and does not stop
     * the others.
     */
    public static void forEach(TenantSchemaProvisioner provisioner, Consumer<String> work) {
        for (String tenant : provisioner.provisionedTenants()) {
            if (TenantIds.normalize(tenant) == null) continue;
            try {
                run(tenant, () -> work.accept(tenant));
            } catch (RuntimeException e) {
                log.error("[tenant {}] {}", tenant, e.getMessage(), e);
            }
        }
    }
}
