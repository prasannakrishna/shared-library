package com.bhagwat.scm.kafka.reader;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class TolerantEventReaderTest {

    // real customer-events message (customerService outbox: envelope around a customer event)
    static final String ENVELOPE = "{\"eventId\":\"36cfb383-94c4-440b-9fd1-6874d70236f9\",\"eventType\":\"CUSTOMER_UPDATED\",\"correlationId\":null,\"source\":\"customerService\","
            + "\"timestamp\":\"2026-12-09T05:16:12.993576Z\",\"payload\":{\"eventId\":\"74d2c3fc\",\"customerId\":\"42d5\",\"eventType\":\"CUSTOMER_UPDATED\","
            + "\"customerPayload\":{\"id\":\"42d5\",\"username\":\"prasanna\"}},\"retryCount\":0,\"headers\":{}}";
    // real customer-order-events message (cartManager: the flat event)
    static final String FLAT = "{\"eventType\":\"CUSTOMER_ORDER_CREATED\",\"orderId\":\"cddb97d0\",\"customerId\":\"retail-132758\",\"quantity\":1,\"pricePerUnit\":75.00}";

    @Test
    void envelopeGivesPayloadIdAndTimestamp() {
        var e = TolerantEventReader.read(ENVELOPE);
        assertTrue(e.envelope());
        assertEquals("36cfb383-94c4-440b-9fd1-6874d70236f9", e.eventId());
        assertEquals("CUSTOMER_UPDATED", e.eventType());
        assertEquals(Instant.parse("2026-12-09T05:16:12.993576Z"), e.timestamp());
        assertEquals("42d5", e.payload().get("customerId").asText());
    }

    @Test
    void flatIsItsOwnPayload() {
        var e = TolerantEventReader.read(FLAT);
        assertFalse(e.envelope());
        assertNull(e.eventId());
        assertNull(e.timestamp());
        assertEquals("cddb97d0", e.payload().get("orderId").asText());
        assertEquals("CUSTOMER_ORDER_CREATED", e.eventType());
    }

    @Test
    void flatWithEventIdAndTypeButNoPayloadIsNotAnEnvelope() {
        var e = TolerantEventReader.read("{\"eventId\":\"pay-success-1\",\"eventType\":\"X\",\"amount\":5}");
        assertFalse(e.envelope());
        assertEquals("pay-success-1", e.eventId());
        assertEquals(5, e.payload().get("amount").asInt());
    }

    @Test
    void numericTimestampAndBadTimestamp() {
        assertEquals(Instant.ofEpochSecond(1700000000L), TolerantEventReader.read("{\"eventId\":\"a\",\"eventType\":\"t\",\"timestamp\":1700000000,\"payload\":{}}").timestamp());
        assertNull(TolerantEventReader.read("{\"eventId\":\"a\",\"eventType\":\"t\",\"timestamp\":\"yesterday\",\"payload\":{}}").timestamp());
    }

    @Test
    void poisonMessagesAreIllegalArgument() {
        for (String bad : new String[]{null, "", "  ", "not json", "[1,2]", "\"text\""}) {
            assertThrows(IllegalArgumentException.class, () -> TolerantEventReader.read(bad), String.valueOf(bad));
        }
    }

    @Test
    void payloadAsConvertsAndRejectsWrongShape() {
        record Order(String orderId, int quantity) { }
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        Order o = TolerantEventReader.read(mapper, FLAT).payloadAs(mapper, Order.class);
        assertEquals("cddb97d0", o.orderId());
        assertThrows(IllegalArgumentException.class, () -> TolerantEventReader.read(mapper, "{\"orderId\":\"x\",\"quantity\":\"many\"}").payloadAs(mapper, Order.class));
    }
}
