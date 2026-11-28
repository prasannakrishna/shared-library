package com.bhagwat.scm.id;

import com.bhagwat.scm.id.InventoryKeyGenerator.FacilityType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InventoryKeyAutoConfigurationTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(InventoryKeyAutoConfiguration.class);

    @Test
    void withoutSetting_thereIsAGeneratorWithNoDefaultFacility() {
        runner.run(ctx -> {
            InventoryKeyGenerator gen = ctx.getBean(InventoryKeyGenerator.class);
            assertThrows(IllegalStateException.class, gen::next);
            assertEquals(FacilityType.STORE, InventoryKeyGenerator.parseFacilityType(gen.next(FacilityType.STORE)));
        });
    }

    @Test
    void withSetting_thatFacilityIsTheDefault() {
        runner.withPropertyValues("inventory.key-generator.facility-type=warehouse", "inventory.key-generator.node-id=5")
                .run(ctx -> assertEquals(FacilityType.WAREHOUSE,
                        InventoryKeyGenerator.parseFacilityType(ctx.getBean(InventoryKeyGenerator.class).next())));
    }

    @Test
    void blankSetting_isTreatedAsNoDefault() {
        runner.withPropertyValues("inventory.key-generator.facility-type= ")
                .run(ctx -> assertThrows(IllegalStateException.class, ctx.getBean(InventoryKeyGenerator.class)::next));
    }
}
