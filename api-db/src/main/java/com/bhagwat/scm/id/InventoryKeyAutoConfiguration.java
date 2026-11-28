package com.bhagwat.scm.id;

import com.bhagwat.scm.id.InventoryKeyGenerator.FacilityType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Auto-configuration for InventoryKeyGenerator.
 *
 * A service that only ever holds inventory in one kind of facility can declare a default in application.yml
 * and then call {@code next()}. Without the setting the generator has no default and callers use
 * {@code next(FacilityType)} with the facility where the operation happens.
 *
 * <pre>{@code
 *   inventory.key-generator:
 *     facility-type: SELLER    # or WAREHOUSE, STORE
 *     node-id: auto            # auto = derive from MAC, or explicit 0-1023
 * }</pre>
 *
 * Then inject:
 * <pre>{@code
 *   @Autowired InventoryKeyGenerator keyGen;
 *   String key = keyGen.next();
 * }</pre>
 */
@Configuration
public class InventoryKeyAutoConfiguration {

    @Value("${inventory.key-generator.facility-type:}")
    private String facilityType;

    @Value("${inventory.key-generator.node-id:auto}")
    private String nodeId;

    @Bean
    @ConditionalOnMissingBean(InventoryKeyGenerator.class)
    public InventoryKeyGenerator inventoryKeyGenerator() {
        // No setting = no default facility: callers use next(FacilityType) with the facility where they operate
        FacilityType type = facilityType == null || facilityType.isBlank()
                ? null : FacilityType.valueOf(facilityType.trim().toUpperCase());

        if ("auto".equalsIgnoreCase(nodeId)) {
            return new InventoryKeyGenerator(type);
        } else {
            return new InventoryKeyGenerator(type, Integer.parseInt(nodeId));
        }
    }
}
