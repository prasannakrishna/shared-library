package com.bhagwat.scm.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
public class TenantAwareDataSource extends AbstractRoutingDataSource {

    private final com.bhagwat.scm.config.MultiTenancyProperties properties;
    private final DataSource targetDataSource;
    private final String baseSchema;

    // Pattern to extract schema name from JDBC URL
    private static final Pattern SCHEMA_PATTERN = Pattern.compile("jdbc:postgresql://[^/]+/([^?]+)");

    public TenantAwareDataSource(DataSource targetDataSource, com.bhagwat.scm.config.MultiTenancyProperties properties) {
        this.targetDataSource = targetDataSource;
        this.properties = properties;
        this.baseSchema = extractSchemaFromDataSource(targetDataSource);

        setTargetDataSources(java.util.Collections.singletonMap("default", targetDataSource));
        setDefaultTargetDataSource(targetDataSource);

        log.info("TenantAwareDataSource initialized with base schema: {}", baseSchema);
    }

    @Override
    protected Object determineCurrentLookupKey() {
        return com.bhagwat.scm.config.TenantContext.getTenantId();
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection connection = targetDataSource.getConnection();
        setSchemaForTenant(connection);
        return connection;
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Connection connection = targetDataSource.getConnection(username, password);
        setSchemaForTenant(connection);
        return connection;
    }

    /**
     * Set the schema based on current tenant
     */
    private void setSchemaForTenant(Connection connection) throws SQLException {
        String raw = TenantContext.getTenantId();
        if (raw == null) {
            // No tenant context: public only. Services that keep tenant tables only in tenant schemas then fail
            // loudly ("relation does not exist") instead of touching another tenant's rows.
            log.debug("No tenant context, using public schema");
            try (Statement st = connection.createStatement()) { st.execute("SET search_path TO public"); }
            return;
        }
        // tenant-x and tenant_x are the same tenant (TenantIds); anything else cannot be a schema name
        String schema = TenantIds.normalize(raw);
        if (schema == null) {
            log.warn("Invalid tenantId format: {}, falling back to public", raw);
            try (Statement st = connection.createStatement()) { st.execute("SET search_path TO public"); }
            return;
        }
        log.debug("Setting search_path for tenant: {}", schema);
        try (Statement st = connection.createStatement()) { st.execute("SET search_path TO \"" + schema + "\", public"); }
    }

    /**
     * Extract base schema name from DataSource JDBC URL
     */
    private String extractSchemaFromDataSource(DataSource dataSource) {
        try {
            Connection connection = dataSource.getConnection();
            String url = connection.getMetaData().getURL();
            connection.close();

            Matcher matcher = SCHEMA_PATTERN.matcher(url);
            if (matcher.find()) {
                String schema = matcher.group(1);
                log.info("Extracted base schema from JDBC URL: {}", schema);
                return schema;
            }

            log.warn("Could not extract schema from JDBC URL: {}", url);
            return "public"; // Default PostgreSQL schema

        } catch (SQLException e) {
            log.error("Error extracting schema from DataSource", e);
            return "public";
        }
    }
}