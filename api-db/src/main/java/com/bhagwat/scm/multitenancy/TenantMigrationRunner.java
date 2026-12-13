package com.bhagwat.scm.multitenancy;

import com.bhagwat.scm.config.MultiTenancyProperties;
import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.List;

/**
 * On every startup, runs Flyway migrate on ALL existing tenant schemas.
 *
 * This ensures that when you add a new migration (e.g. V5__add_column.sql),
 * it gets applied to all existing tenants on the next service restart — not just new ones.
 *
 * Flyway's built-in versioning tracks which migrations have already been applied
 * (via flyway_schema_history in each tenant schema), so only NEW migrations run.
 *
 * This runs AFTER the application is ready, so it doesn't block startup.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "multitenancy", name = "enabled", havingValue = "true", matchIfMissing = true)
public class TenantMigrationRunner {

    private final DataSource rawDataSource;
    private final MultiTenancyProperties properties;
    private final String serviceName;

    public TenantMigrationRunner(DataSource rawDataSource,
                                  MultiTenancyProperties properties,
                                  org.springframework.core.env.Environment env) {
        this.rawDataSource = rawDataSource;
        this.properties = properties;
        this.serviceName = (properties.getProvisioning().getServiceName() != null
                && !properties.getProvisioning().getServiceName().isBlank())
                ? properties.getProvisioning().getServiceName()
                : env.getProperty("spring.application.name", "unknown");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void migrateAllTenants() {
        JdbcTemplate jdbc = new JdbcTemplate(rawDataSource);

        try {
            // Get all tenants that are provisioned for this service
            List<String> tenants = jdbc.queryForList(
                    "SELECT tenant_id FROM public.tenant_registry WHERE service_name = ? AND status = 'PROVISIONED'",
                    String.class,
                    serviceName
            );

            if (tenants.isEmpty()) {
                log.info("[TenantMigrationRunner] No tenants to migrate for '{}'", serviceName);
                return;
            }

            log.info("[TenantMigrationRunner] Running migrations on {} tenant schema(s) for '{}'",
                    tenants.size(), serviceName);

            String migrationsLocation = properties.getProvisioning().getMigrationsLocation();
            int totalApplied = 0;

            for (String tenantId : tenants) {
                try {
                    Flyway flyway = Flyway.configure()
                            .dataSource(rawDataSource)
                            .schemas(tenantId)
                            // several locations may be configured, comma-separated (as the provisioner reads them)
                            .locations(java.util.Arrays.stream(migrationsLocation.split(",")).map(String::trim)
                                    .filter(x -> !x.isEmpty()).toArray(String[]::new))
                            .table("flyway_schema_history")
                            .baselineOnMigrate(true)
                            .baselineVersion("0")
                            .load();

                    int applied = flyway.migrate().migrationsExecuted;
                    if (applied > 0) {
                        log.info("[TenantMigrationRunner] Applied {} new migration(s) to schema '{}'", applied, tenantId);
                        totalApplied += applied;
                    }
                } catch (Exception e) {
                    log.error("[TenantMigrationRunner] Failed to migrate tenant '{}': {}", tenantId, e.getMessage());
                }
            }

            if (totalApplied == 0) {
                log.info("[TenantMigrationRunner] All tenant schemas up to date");
            } else {
                log.info("[TenantMigrationRunner] Total: {} migration(s) applied across {} tenant(s)",
                        totalApplied, tenants.size());
            }

        } catch (Exception e) {
            log.warn("[TenantMigrationRunner] Could not run tenant migrations (registry may not exist): {}",
                    e.getMessage());
        }
    }
}
