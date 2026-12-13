# Consumer formats of the topics that dead-lettered (measured 2026-12-10)

Rule: listeners take the raw JSON `String` and read it with `TolerantEventReader` (`com.bhagwat.scm.kafka.reader`) or a copy of it.
It accepts a `KafkaEventEnvelope` (`eventId`, `eventType`, `payload` object) or a flat object, returns the business payload, the event id
(for idempotency) and the envelope timestamp, and throws `IllegalArgumentException` for a message that is blank, not JSON or not an object.
A listener treats `IllegalArgumentException` as non-retryable (one DLT record, no retry loop). A duplicate is a log line and a return.

| Topic (DLT size at survey) | Producer | Format actually sent | Consumer class / group | Format it expected | Status after this work |
|---|---|---|---|---|---|
| `customer-events` (1149 of 1149) | customerService outbox | Envelope; `payload` = `{eventId,customerId,eventType,customerPayload{id,username,...,addresses[]}}`; no Kafka type header | `query.service.KafkaConsumerService` / `mongo-sync-group` | Flat `CustomerEvent` (typed JSON) | Fixed: reads envelope or flat, null `addresses` tolerated, upsert by customer id |
| `customer-order-events` (8 of 16) | cartManager (CartService) | Flat `CustomerOrderCreatedEvent`, header `__TypeId__=com.bhagwat.retail.cart.dto.CustomerOrderCreatedEvent` | `CustomerOrderEventConsumer` / `order-service` | Typed object via `JsonDeserializer<Object>`; the type mapping did not apply, so a `LinkedHashMap` arrived | Fixed: String listener, parse here, `orderId` duplicate guard |
| `transport.shipment.delivered` (12), `transport.rts.created` (6) | carrierService / transport | Envelope-or-flat JSON text | sellerService `ShipmentStatusConsumer` / `seller-service-tracking`; transportPlanner `RtsCreatedConsumer` / `transport-planner` | String (already rewritten) | Verified by code and offsets only (see report); not redone |
| `payment.customer.transactions` (178 of 354) | paymentService (Kafka Streams topology) | Flat `PaymentSuccessEvent`, header `__TypeId__`; `succeededAt` is an array `[y,m,d,h,mi,s,nano]` | `CustomerTransactionSink` / `payment-customer-sink` | Typed `PaymentSuccessEvent`; container delivers a String: "Cannot convert from [String] to [PaymentSuccessEvent]" | Fixed: String listener + Jackson (jsr310), `transferId` guard. The sink table also refused events with no source wallet (gateway top-ups) and no `transferType` (gateway payments): both columns are now nullable (startup runner `CustomerWalletTransactionSchema`), and a wallet checkout event now carries `CHECKOUT_FROM_WALLET`. Replayed: 178 of 178 rows |
| `inventory-events` (647 of 647) | sellerService `ProductController`, `InventoryPublishProducer` | Flat JSON text (`productId`, `sellerId`, `productVariantId`, `eventType`...) | catalogService `SubscriptionSnapshotRefresher.onInventoryEvent(Map)` / `catalog-snapshot-inventory-group`; `InventoryEventConsumer` / `catalog-service-group` swallows its own errors | `Map` from a String container: not convertible | Fixed: String listener. The 647 records are no longer in the broker (log start offset = end offset = 647, for the topic and its DLT), so the headers could not be read and nothing can be replayed |
| `product-created-topic` (642; 410 failures in `auditdb.failed_events`) | sellerService | Envelope (`KafkaEventEnvelope<ProductCreatedEvent>`) | inventoryService `ProductCreatedConsumer` / `product-mongo-updater-group` | Envelope | Group has lag 0; see report |
| `wms.activity.v2` (3 of 482) | wmsService | Flat snake_case JSON (`event_id`, `idempotency_key`, ...) | billingEngine `WarehouseEventConsumer.onActivity` / `billing-engine.warehouse-capture` | Same | Fixed: duplicate key in the payer's tenant copy no longer aborts the transaction (see report) |
| `payment.collected` (2 of 190) | paymentService | Flat JSON string | escrowGatewayService `EscrowEventConsumer.onPaymentCollected` / `escrow-payment-collected` | Same | Cause: `escrow_holds_status_check` older than `HoldStatus` (`PENDING_PARTNER`). Constraint reconciled at startup |

## Live verification (2026-12-11)
Each group was reset to earliest (service stopped first) and the DLT end offsets compared before and after. All groups ended with lag 0 and no new DLT record.
| Group | Result |
|---|---|
| `mongo-sync-group` | 151 customer documents in Mongo (147 match Postgres, 4 older test documents with no events) |
| `payment-customer-sink` | 178 rows in `customer_wallet_transactions`, one per `transferId` |
| `order-service` | `customer-order-events` replayed, DLT stays at 8 |
| `billing-engine.warehouse-capture` | `wms.activity.v2` replayed, DLT stays at 3 |
| `catalog-service-group` | `inventory-events` has no retained records (log start = end = 647); only new events can prove it |
| `escrow-payment-collected` | `payment.collected` replayed (processed-message marker and `paymentId` check make it idempotent), no new hold, DLT stays 1+1 |
The DLT topics were not touched; their old records remain as evidence.

## Dead-letter store and replay (auditService)
Every `*.DLT` record is copied to `auditdb.dead_letters` (full payload, original topic, partition, offset and consumer group from the Spring headers). Replay moves only the owning group's offsets to the earliest record; it refuses a running group and any group not listed in `audit.replay.idempotent-groups`. A group joins that list only after its consumer has been shown to skip duplicates.
Listed now: `mongo-sync-group`, `payment-customer-sink`, `order-service`, `billing-engine.warehouse-capture`, `catalog-service-group`, `catalog-snapshot-inventory-group`, `escrow-payment-collected`.
Not listed: `seller-service-tracking`, `transport-planner`, `finance-service.freight-invoice`, `inventory-warehouse-stock-sync`. Their 19 dead letters were resolved as IGNORED with the reason in `resolution_notes` (nothing to replay: plans already exist, synthetic events, or superseded by a later stock level).
