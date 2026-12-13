package com.bhagwat.scm.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TenantIdsTest {
    @Test void hyphenAndCaseMapToTheProvisionedSchemaName() {
        assertEquals("tenant_e95d7e16", TenantIds.normalize("tenant-e95d7e16"));
        assertEquals("tenant_668b4491", TenantIds.normalize(" Tenant_668B4491 "));
    }
    @Test void anythingThatCannotBeASchemaIsRefused() {
        assertNull(TenantIds.normalize(null));
        assertNull(TenantIds.normalize(""));
        assertNull(TenantIds.normalize("tenant_1; drop schema public"));
        assertNull(TenantIds.normalize("a\"b"));
        assertThrows(IllegalArgumentException.class, () -> TenantIds.require("x.y"));
    }
}
