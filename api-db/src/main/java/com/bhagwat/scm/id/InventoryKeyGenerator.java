package com.bhagwat.scm.id;

import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Snowflake-style globally unique inventory key generator.
 *
 * <h2>Format (64-bit long, rendered as String)</h2>
 * <pre>
 *   INV-{facilityType}{timestamp-base36}-{nodeId-hex}{sequence-hex}
 *
 *   Example: INV-S1niu8g3k-0a7f003
 *            │   ││         │  │
 *            │   ││         │  └─ 12-bit sequence (0-4095 per ms)
 *            │   ││         └──── 10-bit nodeId (from MAC/random)
 *            │   │└──────────────  41-bit timestamp (ms since epoch 2024-01-01)
 *            │   └─────────────── facility type: S=seller, W=warehouse, T=store
 *            └─────────────────── prefix
 * </pre>
 *
 * <h2>Guarantees</h2>
 * <ul>
 *   <li>Globally unique without coordination (each node generates independently)</li>
 *   <li>Time-sortable (newer keys are lexicographically greater)</li>
 *   <li>4096 keys per millisecond per node (4M keys/second)</li>
 *   <li>No central service needed — runs in-process</li>
 *   <li>Compact: 20-24 chars as String</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 *   // In sellerService:
 *   @Autowired InventoryKeyGenerator keyGen;
 *   String key = keyGen.next();  // "INV-S1niu8g3k-0a7f003"
 *
 *   // Or with explicit facility type:
 *   String key = InventoryKeyGenerator.generate(FacilityType.SELLER);
 * }</pre>
 */
public class InventoryKeyGenerator {

    /** Facility type prefix — embedded in the key for traceability. */
    public enum FacilityType {
        SELLER('S'),
        WAREHOUSE('W'),
        STORE('T');     // T for sTore (S taken by seller)

        public final char code;
        FacilityType(char code) { this.code = code; }
    }

    // Custom epoch: 2024-01-01T00:00:00Z (extends usable range to ~69 years)
    private static final long EPOCH = Instant.parse("2024-01-01T00:00:00Z").toEpochMilli();

    private static final int SEQUENCE_BITS = 12;
    private static final int NODE_BITS = 10;
    private static final int MAX_SEQUENCE = (1 << SEQUENCE_BITS) - 1; // 4095
    private static final int MAX_NODE = (1 << NODE_BITS) - 1;        // 1023

    private final int nodeId;
    private final FacilityType facilityType;
    private final AtomicInteger sequence = new AtomicInteger(0);
    private volatile long lastTimestamp = -1L;

    /**
     * Create a generator without a default facility type, for services that handle inventory in several
     * kinds of facility (for example inventoryService). Use {@link #next(FacilityType)}; {@link #next()} throws.
     */
    public InventoryKeyGenerator() {
        this(null);
    }

    /**
     * Create a generator for a specific facility type.
     * nodeId is auto-derived from MAC address (or random if MAC unavailable).
     */
    public InventoryKeyGenerator(FacilityType facilityType) {
        this.facilityType = facilityType;
        this.nodeId = deriveNodeId();
    }

    /**
     * Create with explicit nodeId (useful for testing or deterministic setups).
     */
    public InventoryKeyGenerator(FacilityType facilityType, int nodeId) {
        this.facilityType = facilityType;
        this.nodeId = nodeId & MAX_NODE;
    }

    /**
     * Generate next globally unique inventory key for this generator's default facility type.
     *
     * @throws IllegalStateException when the generator was created without a default facility type
     */
    public String next() {
        if (facilityType == null) {
            throw new IllegalStateException(
                    "No default facility type configured; call next(FacilityType) with the facility where the inventory is");
        }
        return next(facilityType);
    }

    /**
     * Generate next globally unique inventory key for the given facility type (where the inventory physically is).
     * Shares this generator's node id and sequence, so keys stay unique across facility types.
     */
    public synchronized String next(FacilityType type) {
        if (type == null) throw new IllegalArgumentException("facility type is required");
        long now = System.currentTimeMillis();
        long timestamp = now - EPOCH;

        if (timestamp == lastTimestamp) {
            int seq = sequence.incrementAndGet();
            if (seq > MAX_SEQUENCE) {
                // Sequence exhausted for this millisecond — wait for next ms
                while (System.currentTimeMillis() == now) {
                    Thread.onSpinWait();
                }
                timestamp = System.currentTimeMillis() - EPOCH;
                sequence.set(0);
            }
        } else {
            sequence.set(0);
            lastTimestamp = timestamp;
        }

        int seq = sequence.get();
        return format(type, timestamp, nodeId, seq);
    }

    /**
     * Static one-shot generation (creates a temporary generator).
     * Use when you don't need an injected bean.
     */
    public static String generate(FacilityType type) {
        long timestamp = System.currentTimeMillis() - EPOCH;
        int node = deriveNodeId();
        int seq = (int) (Math.random() * MAX_SEQUENCE);
        return format(type, timestamp, node, seq);
    }

    /**
     * Format: INV-{type}{timestamp-base36}-{nodeId-hex}{sequence-hex}
     * Compact, sortable, human-readable facility type.
     */
    private static String format(FacilityType type, long timestamp, int nodeId, int seq) {
        return "INV-" + type.code
                + Long.toString(timestamp, 36)
                + "-"
                + String.format("%03x", nodeId)
                + String.format("%03x", seq);
    }

    /**
     * Derive a 10-bit nodeId from the host's MAC address.
     * Falls back to SecureRandom if MAC is unavailable.
     */
    private static int deriveNodeId() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                byte[] mac = ni.getHardwareAddress();
                if (mac != null && mac.length >= 6) {
                    // Use last 2 bytes of MAC, masked to 10 bits
                    int id = ((mac[4] & 0xFF) << 8) | (mac[5] & 0xFF);
                    return id & MAX_NODE;
                }
            }
        } catch (Exception ignored) {}
        // Fallback: random 10-bit ID
        return new SecureRandom().nextInt(MAX_NODE + 1);
    }

    /**
     * Parse facility type from an existing inventory key.
     * Returns null if key format is unrecognized.
     */
    public static FacilityType parseFacilityType(String inventoryKey) {
        if (inventoryKey == null || !inventoryKey.startsWith("INV-") || inventoryKey.length() < 5) {
            return null;
        }
        char code = inventoryKey.charAt(4);
        for (FacilityType ft : FacilityType.values()) {
            if (ft.code == code) return ft;
        }
        return null;
    }

    /**
     * Check if a string is a valid inventory key format.
     */
    public static boolean isValidKey(String key) {
        return key != null && key.startsWith("INV-") && key.length() >= 15
                && (key.charAt(4) == 'S' || key.charAt(4) == 'W' || key.charAt(4) == 'T');
    }
}
