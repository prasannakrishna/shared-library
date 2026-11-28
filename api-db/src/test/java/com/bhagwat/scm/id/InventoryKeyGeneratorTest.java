package com.bhagwat.scm.id;

import com.bhagwat.scm.id.InventoryKeyGenerator.FacilityType;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InventoryKeyGeneratorTest {

    @Test
    void nextWithType_stampsThatFacility_andParsesBack() {
        InventoryKeyGenerator gen = new InventoryKeyGenerator(null, 7);
        assertEquals(FacilityType.SELLER, InventoryKeyGenerator.parseFacilityType(gen.next(FacilityType.SELLER)));
        assertEquals(FacilityType.WAREHOUSE, InventoryKeyGenerator.parseFacilityType(gen.next(FacilityType.WAREHOUSE)));
        assertEquals(FacilityType.STORE, InventoryKeyGenerator.parseFacilityType(gen.next(FacilityType.STORE)));
        assertTrue(InventoryKeyGenerator.isValidKey(gen.next(FacilityType.STORE)));
    }

    @Test
    void nextWithoutDefault_throws_nextWithNullType_throws() {
        InventoryKeyGenerator gen = new InventoryKeyGenerator();
        assertThrows(IllegalStateException.class, gen::next);
        assertThrows(IllegalArgumentException.class, () -> gen.next(null));
    }

    @Test
    void defaultType_stillWorksForSingleFacilityServices() {
        InventoryKeyGenerator gen = new InventoryKeyGenerator(FacilityType.SELLER, 3);
        assertEquals(FacilityType.SELLER, InventoryKeyGenerator.parseFacilityType(gen.next()));
        assertEquals(FacilityType.WAREHOUSE, InventoryKeyGenerator.parseFacilityType(gen.next(FacilityType.WAREHOUSE)));
    }

    @Test
    void keysStayUnique_whenTypesAreMixed_inATightLoop() {
        InventoryKeyGenerator gen = new InventoryKeyGenerator(null, 11);
        FacilityType[] types = FacilityType.values();
        Set<String> keys = new HashSet<>();
        Set<String> withoutTypeLetter = new HashSet<>();
        for (int i = 0; i < 50_000; i++) {
            String key = gen.next(types[i % types.length]);
            assertTrue(keys.add(key), "duplicate key " + key);
            // uniqueness must not depend on the facility letter
            assertTrue(withoutTypeLetter.add(key.substring(5)), "duplicate apart from facility letter: " + key);
        }
    }

    @Test
    void keysStayUnique_acrossThreads() {
        InventoryKeyGenerator gen = new InventoryKeyGenerator(null, 12);
        Set<String> keys = ConcurrentHashMap.newKeySet();
        IntStream.range(0, 40_000).parallel()
                .forEach(i -> assertTrue(keys.add(gen.next(i % 2 == 0 ? FacilityType.STORE : FacilityType.SELLER))));
        assertEquals(40_000, keys.size());
    }
}
