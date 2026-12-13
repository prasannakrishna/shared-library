package com.bhagwat.scm.filter;

import com.bhagwat.scm.config.MultiTenancyProperties;
import com.bhagwat.scm.config.TenantContext;
import com.bhagwat.scm.config.TenantIds;
import com.bhagwat.scm.multitenancy.OrgTenantResolver;
import com.bhagwat.scm.multitenancy.TenantSchemaProvisioner;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/**
 * Resolves tenantId from the JWT Bearer token in the Authorization header.
 * Extracts the configured claim (default: "tenantId") from the token payload and stores it in
 * {@link TenantContext} as its schema name ({@link TenantIds#normalize}: {@code tenant-x} → {@code tenant_x}).
 *
 * The tenantId in the JWT comes from Keycloak/authService which stores it
 * from the organization table in userService. The signature is checked by the service's bearer filter.
 *
 * Optional, per service:
 * <ul>
 *   <li>{@code multitenancy.provisioning.on-demand=true}: the tenant's schema is created (and migrated) on its first
 *       request, for services every org uses (finance, contracts, billing).</li>
 *   <li>{@code multitenancy.party-guard=true}: a request that names a party ({@code X-Party-Id}) must name an org of
 *       its own tenant, else 403. Stops a caller from reading another org's records by changing a header.</li>
 *   <li>{@code multitenancy.party-tenant-fallback=true}: a call whose token has no tenant (service token) works in the
 *       tenant of the {@code X-Party-Id} it acts for.</li>
 * </ul>
 */
@Slf4j
@RequiredArgsConstructor
public class TenantInterceptor implements HandlerInterceptor {

    public static final String PARTY_HEADER = "X-Party-Id";

    private final MultiTenancyProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private TenantSchemaProvisioner provisioner;
    private OrgTenantResolver orgTenants;

    public TenantInterceptor(MultiTenancyProperties properties, TenantSchemaProvisioner provisioner, OrgTenantResolver orgTenants) {
        this(properties);
        this.provisioner = provisioner;
        this.orgTenants = orgTenants;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!properties.isEnabled()) {
            log.debug("Multi-tenancy is disabled");
            return true;
        }

        Map<String, Object> claims = claims(request);
        Object raw = claims.get(properties.getTenantIdClaimName());
        String tenantId = raw == null ? null : TenantIds.normalize(raw.toString());
        if (raw != null && tenantId == null) log.warn("Token tenant claim '{}' is not a tenant id", raw);

        if (tenantId == null && properties.isPartyTenantFallback() && orgTenants != null) {
            String party = request.getHeader(PARTY_HEADER);
            tenantId = party == null || party.isBlank() ? null : orgTenants.tenantOf(party.trim()).orElse(null);
            if (tenantId != null) log.debug("Service call for party {}: tenant {}", party, tenantId);
        }

        if (tenantId == null) {
            handleMissingTenant();
        } else {
            TenantContext.setTenantId(tenantId);
            log.debug("Tenant context set: {}", tenantId);
        }

        String party = request.getHeader(PARTY_HEADER);
        if (isPlatformParty(party)) {
            // the platform's own books; the service checks that the caller holds the platform role
            TenantContext.setTenantId(TenantIds.require(properties.getPlatformTenant()));
            if (provisioner != null) provisioner.ensure(TenantContext.getTenantId());
            return true;
        }

        String current = TenantContext.getTenantId();
        if (current != null && properties.getProvisioning().isOnDemand() && provisioner != null) {
            provisioner.ensure(current);
        }
        if (current != null && properties.isPartyGuard()) {
            guardParty(request, current, claims);
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        TenantContext.clear();
    }

    private boolean isPlatformParty(String party) {
        String p = properties.getPlatformPartyId();
        return p != null && !p.isBlank() && party != null && p.equals(party.trim());
    }

    /** {@code X-Party-Id} must be the token's own org, or another org of the same tenant. */
    private void guardParty(HttpServletRequest request, String tenant, Map<String, Object> claims) {
        String party = request.getHeader(PARTY_HEADER);
        if (party == null || party.isBlank()) return;
        Object org = claims.get("orgId");
        if (org != null && party.equals(org.toString())) return;
        Optional<String> partyTenant = orgTenants == null ? Optional.empty() : orgTenants.tenantOf(party);
        if (partyTenant.isPresent() && partyTenant.get().equals(tenant)) return;
        log.warn("[tenant] {} {}: party {} is not in tenant {}", request.getMethod(), request.getRequestURI(), party, tenant);
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "party " + party + " is not an org of your tenant");
    }

    private Map<String, Object> claims(HttpServletRequest request) {
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            log.debug("No Bearer token in request");
            return Map.of();
        }
        try {
            String[] parts = authHeader.substring(7).split("\\.");
            if (parts.length < 2) {
                log.warn("Invalid JWT format");
                return Map.of();
            }
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            @SuppressWarnings("unchecked")
            Map<String, Object> claims = objectMapper.readValue(payloadBytes, Map.class);
            return claims;
        } catch (Exception e) {
            log.warn("Failed to decode JWT payload: {}", e.getMessage());
            return Map.of();
        }
    }

    private void handleMissingTenant() {
        if (properties.getDefaultTenantId() != null) {
            TenantContext.setTenantId(TenantIds.normalize(properties.getDefaultTenantId()));
            log.debug("Using default tenant: {}", properties.getDefaultTenantId());
        } else if (properties.isFailOnMissingTenant()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Tenant ID is required but not found in request");
        }
    }
}
