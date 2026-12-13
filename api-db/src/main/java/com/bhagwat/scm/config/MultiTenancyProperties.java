package com.bhagwat.scm.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "multitenancy")
public class MultiTenancyProperties {

    /** Claim name for tenant ID in JWT (default: tenantId) */
    private String tenantIdClaimName = "tenantId";

    /** Enable multi-tenancy (default: true) */
    private boolean enabled = true;

    /** @deprecated No longer used — tenantId is used directly as the schema name */
    @Deprecated
    private String schemaSeparator = "_";

    /** Default tenant ID to use when no tenant is found in JWT */
    private String defaultTenantId;

    /**
     * If true and no tenant found, throws exception.
     * If false, falls back to defaultTenantId or continues without tenant.
     */
    private boolean failOnMissingTenant = true;

    /**
     * If true, a request's {@code X-Party-Id} must be an org of the token's tenant (else 403).
     * Needs {@link #orgDirectoryUrl}.
     */
    private boolean partyGuard = false;

    /**
     * If true, a request whose token has no tenant claim (a service token; no token in dev) takes the tenant of its
     * {@code X-Party-Id} org: a service acting for a party. Safe only where the bearer filter enforces valid tokens.
     */
    private boolean partyTenantFallback = false;

    /**
     * The platform's own party id (e.g. COMMART). A request acting for it ({@code X-Party-Id}) works in
     * {@link #platformTenant}; the service still checks the caller's platform role. Off when blank.
     */
    private String platformPartyId;

    /** Schema of the platform's own books (escrow, commission, nodal). */
    private String platformTenant = "tenant_platform";

    /** userService base URL, for org id → tenant id ({@code GET /api/orgs/{orgId}}). */
    private String orgDirectoryUrl = "http://localhost:8087";

    /** Tenant schema provisioning configuration */
    private Provisioning provisioning = new Provisioning();

    @Data
    public static class Provisioning {
        /**
         * Classpath location of Flyway tenant migration scripts.
         * These are run in each new tenant's schema when it is provisioned.
         */
        private String migrationsLocation = "classpath:db/migration/tenants";

        /**
         * Service name stored in tenant_registry to distinguish per-service provisioning.
         * Defaults to ${spring.application.name} if left blank.
         */
        private String serviceName;

        /**
         * If true, a tenant's schema is created and migrated on its first request or scoped call
         * (services every org uses). If false, only on ORG_CREATED / explicit provision.
         */
        private boolean onDemand = false;
    }
}