package com.bhagwat.scm.multitenancy;

import com.bhagwat.scm.config.TenantIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Org id → tenant schema, from userService ({@code GET /api/orgs/{orgId}} → {@code tenantId}), normalised by
 * {@link TenantIds}. For work that arrives without a caller's token (Kafka, jobs) or that concerns another party.
 * An org's tenant never changes, so answers are cached; failures are not.
 */
@Slf4j
public class OrgTenantResolver {
    private final RestClient userService;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public OrgTenantResolver(String userServiceUrl) {
        this(userServiceUrl, null);
    }
    /** @param tokens this service's own token for userService's API (userService refuses calls without one when it enforces tokens); null sends none */
    public OrgTenantResolver(String userServiceUrl, ServiceTokenSource tokens) {
        RestClient.Builder b = RestClient.builder().baseUrl(userServiceUrl);
        if (tokens != null) {
            b.requestInterceptor((req, body, exec) -> {
                String t = tokens.token();
                if (t != null) req.getHeaders().setBearerAuth(t);
                return exec.execute(req, body);
            });
        }
        this.userService = b.build();
    }

    /** For tests and for services that know some mappings up front. */
    public void remember(String orgId, String tenantId) {
        cache.put(orgId, TenantIds.require(tenantId));
    }

    public Optional<String> tenantOf(String orgId) {
        if (orgId == null || orgId.isBlank()) return Optional.empty();
        String cached = cache.get(orgId);
        if (cached != null) return Optional.of(cached);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> org = userService.get().uri("/api/orgs/{orgId}", orgId).retrieve().body(Map.class);
            Object tenantId = org == null ? null : org.get("tenantId");
            String schema = tenantId == null ? null : TenantIds.normalize(tenantId.toString());
            if (schema == null) {
                log.warn("No tenant for org {}", orgId);
                return Optional.empty();
            }
            cache.put(orgId, schema);
            return Optional.of(schema);
        } catch (Exception e) {
            log.warn("Could not resolve the tenant of org {}: {}", orgId, e.getMessage());
            return Optional.empty();
        }
    }

    /** As {@link #tenantOf}, failing when the org has no tenant. */
    public String require(String orgId) {
        return tenantOf(orgId).orElseThrow(() -> new IllegalStateException("no tenant for org " + orgId));
    }
}
