package dev.alimov.telegram.queue.pulsar;

import dev.alimov.telegram.core.ReadableReactiveChannel;
import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.PulsarClientException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A {@link ReadableReactiveChannel} that consumes messages from an Apache Pulsar topic through a Pulsar {@link Consumer}.
 * <p>
 * {@link #subscribe()} emits messages as they arrive and stays open while the topic is idle. It completes when the
 * consumer is closed, for example by {@link #close()}, and fails when receiving fails. Messages are received only as
 * fast as the subscriber requests them, without blocking a thread while waiting, and are emitted on the channel's
 * {@link Scheduler} ({@link Schedulers#boundedElastic()} by default), so subscribers may block while handling a message.
 * <p>
 * Messages are not acknowledged automatically: call {@link #acknowledge(Message)} once a message is handled, or
 * {@link #negativeAcknowledge(Message)} to have Pulsar redeliver it. A message received for a subscriber that cancels
 * before it is emitted is negatively acknowledged, so Pulsar redelivers it.
 * <p>
 * The channel owns the consumer: {@link #close()} closes it.
 *
 * @param <T> the type of the payload of the consumed messages
 */
public class PulsarReadableReactiveChannel<T> implements ReadableReactiveChannel<Message<T>> {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PulsarReadableReactiveChannel.class);

    private final Consumer<T> consumer;
    private final Scheduler scheduler;

    /**
     * Creates a channel that emits messages on {@link Schedulers#boundedElastic()}.
     */
    public PulsarReadableReactiveChannel(Consumer<T> consumer) {
        this(consumer, Schedulers.boundedElastic());
    }

    /**
     * Creates a channel that emits messages on the given scheduler.
     */
    public PulsarReadableReactiveChannel(Consumer<T> consumer, Scheduler scheduler) {
        this.consumer = Objects.requireNonNull(consumer, "consumer");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    public Mono<Void> acknowledge(Message<T> message) {
        log.debug("acknowledge: {}", message.getMessageId());
        return Mono.fromFuture(consumer.acknowledgeAsync(message));
    }

    public void negativeAcknowledge(Message<T> message) {
        consumer.negativeAcknowledge(message);
    }

    @Override
    public Flux<Message<T>> subscribe() {
        return Flux.create(sink -> new Receiver(sink, scheduler.createWorker()).start());
    }

    @Override
    public void close() {
        try {
            consumer.close();
        } catch (PulsarClientException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Serves one subscriber: keeps at most one {@link Consumer#receiveAsync()} outstanding, and only while the subscriber
     * has requested more messages than it got.
     */
    private final class Receiver {
        private final FluxSink<Message<T>> sink;
        private final Scheduler.Worker worker;
        private final AtomicInteger wip = new AtomicInteger();
        private final AtomicReference<CompletableFuture<Message<T>>> pending = new AtomicReference<>();
        private volatile boolean done;

        Receiver(FluxSink<Message<T>> sink, Scheduler.Worker worker) {
            this.sink = sink;
            this.worker = worker;
        }

        void start() {
            sink.onRequest(requested -> receiveIfRequested());
            sink.onDispose(this::dispose);
            receiveIfRequested();
        }

        private void receiveIfRequested() {
            if (wip.getAndIncrement() != 0) {
                return;
            }
            do {
                if (!done && pending.get() == null && sink.requestedFromDownstream() > 0) {
                    CompletableFuture<Message<T>> receive = consumer.receiveAsync();
                    pending.set(receive);
                    receive.whenComplete((message, error) -> deliver(receive, message, error));
                }
            } while (wip.decrementAndGet() != 0);
        }

        /**
         * Hands the outcome of a receive to the worker, which emits in order and off Pulsar's internal threads.
         */
        private void deliver(CompletableFuture<Message<T>> receive, Message<T> message, Throwable error) {
            try {
                worker.schedule(() -> onReceived(receive, message, error));
            } catch (RejectedExecutionException e) {
                // the subscriber is gone and the worker disposed
                redeliver(message);
            }
        }

        private void onReceived(CompletableFuture<Message<T>> receive, Message<T> message, Throwable error) {
            pending.compareAndSet(receive, null);

            if (done) {
                redeliver(message);
                return;
            }

            if (error != null) {
                Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
                if (cause instanceof CancellationException) {
                    return;
                }
                if (cause instanceof PulsarClientException.AlreadyClosedException) {
                    log.debug("consumer closed, completing: {}", cause.getMessage());
                    sink.complete();
                } else {
                    sink.error(cause);
                }
                return;
            }

            log.debug("msg: {}", message.getMessageId());
            sink.next(message);
            receiveIfRequested();
        }

        /**
         * Cancellation or termination: stop receiving, cancel the outstanding receive (Pulsar keeps its message for the
         * next receive), and dispose the worker after the deliveries already queued on it.
         */
        private void dispose() {
            done = true;

            CompletableFuture<Message<T>> receive = pending.get();
            if (receive != null) {
                receive.cancel(false);
            }

            try {
                worker.schedule(worker::dispose);
            } catch (RejectedExecutionException e) {
                worker.dispose();
            }
        }

        private void redeliver(Message<T> message) {
            if (message == null) {
                return;
            }
            log.debug("subscriber gone, negatively acknowledging {} for redelivery", message.getMessageId());
            try {
                consumer.negativeAcknowledge(message);
            } catch (RuntimeException e) {
                log.warn("can't negatively acknowledge {}, Pulsar redelivers it once the consumer reconnects",
                         message.getMessageId(), e);
            }
        }
    }
}
