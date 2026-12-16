package dev.alimov.telegram.queue.pulsar;

import org.apache.pulsar.client.api.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.test.StepVerifier;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PulsarReadableReactiveChannelIT {


    private static final Logger log = LoggerFactory.getLogger(PulsarReadableReactiveChannelIT.class);
    private PulsarClient pulsarClient;
    private PulsarReadableReactiveChannel<String> pulsarReadableReactiveChannel;
    private PulsarWritableReactiveChannel<String> pulsarWritableReactiveChannel;
    private Consumer<String> consumer;
    private Producer<String> producer;

    private String topic;

    @BeforeEach
    void setUp() throws Exception {
        topic = "persistent://public/default/in-" + System.currentTimeMillis();
        pulsarClient = PulsarClient.builder()
                                   .serviceUrl("pulsar://localhost:6650")
                                   .build();

        consumer = createConsumer("test-%s".formatted(UUID.randomUUID()));
        pulsarReadableReactiveChannel = new PulsarReadableReactiveChannel<String>(consumer);

        producer = pulsarClient.newProducer(Schema.STRING)
                               .topic(topic)
                               .producerName("test")
                               .create();
        pulsarWritableReactiveChannel = new PulsarWritableReactiveChannel<String>(producer);
    }

    @AfterEach
    void tearDown() throws Exception {
        pulsarWritableReactiveChannel.close();
        pulsarReadableReactiveChannel.close();

        if (pulsarClient != null) {
            pulsarClient.close();
        }

    }

    @Test
    void publishAndSubscribe_singleMessage() throws PulsarClientException, InterruptedException {

        StepVerifier.create(
                            pulsarWritableReactiveChannel.publish(
                                                                 "hello"
                                                         )
                                                         .then()
                    )
                    .verifyComplete();

        StepVerifier.create(pulsarReadableReactiveChannel.subscribe()
                                                         .take(1))
                    .assertNext(received -> {
                        log.info("Received message: {}", received);
                        assertEquals("hello", received.getValue());
                    })
                    .expectComplete()
                    .verify(Duration.ofSeconds(30));

        Thread.sleep(1000); // to ack msg id
    }

    @Test
    void publishAndSubscribe_multipleMessages() {

        for (int i = 0; i < 4; i++) {
            StepVerifier.create(
                                pulsarWritableReactiveChannel.publish("hello-%d".formatted(i))
                        )
                        .expectNextCount(1)
                        .verifyComplete();
        }


        StepVerifier.create(pulsarReadableReactiveChannel.subscribe()
                                                         .flatMap(msg -> {
                                                             return pulsarReadableReactiveChannel.acknowledge(msg)
                                                                                                 .thenReturn(msg.getValue());
                                                         })
                                                         .take(4)
                    )
                    .expectNext("hello-0")
                    .expectNext("hello-1")
                    .expectNext("hello-2")
                    .expectNext("hello-3")
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));

    }

    @Test
    void staysOpenAfterTopicIsDrained() {
        publish("msg-0", "msg-1", "msg-2", "msg-3", "msg-4", "msg-5", "msg-6", "msg-7", "msg-8", "msg-9");

        StepVerifier.create(pulsarReadableReactiveChannel.subscribe()
                                                         .flatMap(msg -> pulsarReadableReactiveChannel.acknowledge(msg)
                                                                                                      .thenReturn(msg.getValue())))
                    .expectNextCount(10)
                    .expectNoEvent(Duration.ofSeconds(1))
                    .then(() -> publish("late"))
                    .expectNext("late")
                    .thenCancel()
                    .verify(Duration.ofSeconds(30));
    }

    @Test
    void completesWhenChannelIsClosed() {
        StepVerifier.create(pulsarReadableReactiveChannel.subscribe())
                    .expectSubscription()
                    .expectNoEvent(Duration.ofMillis(500))
                    .then(pulsarReadableReactiveChannel::close)
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));

        assertFalse(consumer.isConnected(), "close() closes the consumer");
    }

    @Test
    void deliversEveryMessageToLongRunningSubscriber() throws InterruptedException {
        // flatMap requests many messages at once; messages arrive in bursts with idle gaps between them
        Set<String> received = ConcurrentHashMap.newKeySet();
        AtomicInteger deliveries = new AtomicInteger();
        Disposable subscription = pulsarReadableReactiveChannel.subscribe()
                                                               .flatMap(msg -> pulsarReadableReactiveChannel.acknowledge(msg)
                                                                                                            .thenReturn(msg.getValue()))
                                                               .subscribe(value -> {
                                                                   received.add(value);
                                                                   deliveries.incrementAndGet();
                                                               });
        try {
            for (int burst = 0; burst < 5; burst++) {
                for (int i = 0; i < 20; i++) {
                    publish("msg-%d-%d".formatted(burst, i));
                }
                Thread.sleep(300);
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (received.size() < 100 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            Thread.sleep(500);

            assertEquals(100, received.size(), "distinct messages received");
            assertEquals(100, deliveries.get(), "deliveries (no duplicates)");
        } finally {
            subscription.dispose();
        }
    }

    @Test
    void negativelyAcknowledgedMessageIsRedelivered() throws PulsarClientException {
        Consumer<String> retryingConsumer = pulsarClient.newConsumer(Schema.STRING)
                                                        .topic(topic)
                                                        .subscriptionName("retry-%s".formatted(UUID.randomUUID()))
                                                        .subscriptionInitialPosition(SubscriptionInitialPosition.Earliest)
                                                        .subscriptionType(SubscriptionType.Shared)
                                                        .negativeAckRedeliveryDelay(1, TimeUnit.SECONDS)
                                                        .subscribe();
        try (PulsarReadableReactiveChannel<String> channel = new PulsarReadableReactiveChannel<>(retryingConsumer)) {
            publish("retry-me");
            AtomicInteger attempts = new AtomicInteger();

            StepVerifier.create(channel.subscribe()
                                       .concatMap(msg -> {
                                           if (attempts.incrementAndGet() == 1) {
                                               channel.negativeAcknowledge(msg);
                                               return Mono.empty();
                                           }
                                           return channel.acknowledge(msg).thenReturn(msg.getValue());
                                       })
                                       .take(1))
                        .expectNext("retry-me")
                        .expectComplete()
                        .verify(Duration.ofSeconds(30));

            assertEquals(2, attempts.get(), "delivery attempts");
        }
    }

    @Test
    void cancelledSubscriptionLeavesLaterMessagesToNextSubscriber() throws InterruptedException {
        Disposable first = pulsarReadableReactiveChannel.subscribe().subscribe();
        Thread.sleep(300);
        first.dispose();

        publish("after-cancel");

        StepVerifier.create(pulsarReadableReactiveChannel.subscribe()
                                                         .take(1)
                                                         .map(Message::getValue))
                    .expectNext("after-cancel")
                    .expectComplete()
                    .verify(Duration.ofSeconds(10));
    }

    @Test
    void waitsWithoutHoldingSchedulerThreadAndEmitsOnIt() throws PulsarClientException {
        Scheduler single = Schedulers.newSingle("channel-it");
        List<PulsarReadableReactiveChannel<String>> readers = new ArrayList<>();
        List<PulsarWritableReactiveChannel<String>> writers = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                String channelTopic = topic + "-" + i;
                readers.add(new PulsarReadableReactiveChannel<>(pulsarClient.newConsumer(Schema.STRING)
                                                                            .topic(channelTopic)
                                                                            .subscriptionName("single-%d".formatted(i))
                                                                            .subscriptionInitialPosition(SubscriptionInitialPosition.Earliest)
                                                                            .subscribe(),
                                                                single));
                writers.add(new PulsarWritableReactiveChannel<>(pulsarClient.newProducer(Schema.STRING)
                                                                            .topic(channelTopic)
                                                                            .create()));
            }
            Set<String> emittingThreads = ConcurrentHashMap.newKeySet();

            Flux<String> all = Flux.merge(readers.stream()
                                                 .map(reader -> reader.subscribe()
                                                                      .doOnNext(msg -> emittingThreads.add(Thread.currentThread().getName()))
                                                                      .flatMap(msg -> reader.acknowledge(msg).thenReturn(msg.getValue())))
                                                 .toList());

            StepVerifier.create(all)
                        .expectSubscription()
                        .expectNoEvent(Duration.ofMillis(300))
                        .then(() -> {
                            // three subscriptions are waiting for messages: the scheduler's only thread must be free
                            assertEquals("free", Mono.fromCallable(() -> "free")
                                                     .subscribeOn(single)
                                                     .block(Duration.ofMillis(500)));
                            for (int i = 0; i < 3; i++) {
                                writers.get(i).publish("msg-%d".formatted(i)).block(Duration.ofSeconds(10));
                            }
                        })
                        .expectNextCount(3)
                        .thenCancel()
                        .verify(Duration.ofSeconds(30));

            assertTrue(emittingThreads.stream().allMatch(name -> name.startsWith("channel-it")),
                       "messages emitted on the channel's scheduler: " + emittingThreads);
        } finally {
            readers.forEach(PulsarReadableReactiveChannel::close);
            writers.forEach(PulsarWritableReactiveChannel::close);
            single.dispose();
        }
    }

    @Test
    void closeClosesTheProducer() {
        pulsarWritableReactiveChannel.close();

        assertFalse(producer.isConnected(), "close() closes the producer");
    }

    private void publish(String... messages) {
        for (String message : messages) {
            StepVerifier.create(pulsarWritableReactiveChannel.publish(message))
                        .expectNextCount(1)
                        .verifyComplete();
        }
    }

    private Consumer<String> createConsumer(String subscriptionName) throws PulsarClientException {
        return pulsarClient.newConsumer(Schema.STRING)
                           .topic(topic)
                           .subscriptionName(subscriptionName)
                           .consumerName("test")
                           .subscriptionInitialPosition(SubscriptionInitialPosition.Earliest)
                           .subscriptionMode(SubscriptionMode.Durable)
                           .subscriptionType(SubscriptionType.Shared)
                           .receiverQueueSize(1)
                           .subscribe();
    }
}
