package com.bhagwat.scm.kafka.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;

/**
 * Starts Kafka listener containers in a background retry loop instead of
 * synchronously during context refresh.
 *
 * Without this, a Kafka broker that isn't reachable at the exact moment a
 * listener container tries to start takes down the whole application: the
 * ConsumerFactory throws while constructing the KafkaConsumer, that
 * propagates up through KafkaListenerEndpointRegistry.start() during
 * DefaultLifecycleProcessor's startup phase, and Spring Boot treats it as a
 * fatal ApplicationContext failure -- the app's REST endpoints never come up
 * either, even though they have nothing to do with Kafka. This has caused
 * full-service outages (not just degraded Kafka consumption) that required
 * a human to notice and manually restart the service once the broker was
 * back.
 *
 * Pairs with KafkaConsumerConfig.kafkaListenerContainerFactory()'s
 * setAutoStartup(false), which stops Spring from also attempting the
 * synchronous start that hits this same failure. Listener startup is
 * retried here with exponential backoff until it succeeds, so a service
 * that boots while Kafka happens to be down still serves HTTP traffic
 * immediately and starts consuming as soon as Kafka becomes reachable,
 * with no restart needed.
 */
@Slf4j
@RequiredArgsConstructor
public class KafkaListenerStartupResilience {

    private final KafkaListenerEndpointRegistry registry;

    private static final long INITIAL_DELAY_MS = 5_000;
    private static final long MAX_DELAY_MS = 60_000;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        Thread starter = new Thread(this::retryUntilStarted, "kafka-listener-startup-retry");
        starter.setDaemon(true);
        starter.start();
    }

    private void retryUntilStarted() {
        long delay = INITIAL_DELAY_MS;
        while (true) {
            try {
                registry.start();
                log.info("Kafka listener containers started");
                return;
            } catch (Exception e) {
                log.warn("Kafka listener containers failed to start ({}) -- retrying in {}ms",
                        e.getMessage(), delay);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                delay = Math.min(delay * 2, MAX_DELAY_MS);
            }
        }
    }
}
