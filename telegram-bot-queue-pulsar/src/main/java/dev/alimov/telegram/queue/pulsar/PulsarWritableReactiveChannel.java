package dev.alimov.telegram.queue.pulsar;

import dev.alimov.telegram.core.WritableReactiveChannel;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.api.Producer;
import org.apache.pulsar.client.api.PulsarClientException;
import reactor.core.publisher.Mono;

import java.io.UncheckedIOException;
import java.util.Objects;

/**
 * A reactive implementation of {@link WritableReactiveChannel} for publishing messages
 * to an Apache Pulsar topic. This class integrates with the Apache Pulsar's {@link Producer}
 * to enable non-blocking, asynchronous message publishing using Reactor's {@link Mono}.
 *
 * @param <T> the type of the messages to be published to the Pulsar topic
 *
 * The key functionalities provided by this class include:
 * - Publishing messages reactively using the {@link #publish(Object)} method, which returns a {@link Mono}
 *   that completes when the message has been successfully sent and yields the resulting {@link MessageId}.
 * - Closing the underlying Pulsar producer via the {@link #close()} method: the channel owns the producer.
 *
 * This class ensures compatibility with reactive programming principles and is designed to handle
 * asynchronous operations efficiently.
 */
public class PulsarWritableReactiveChannel<T> implements WritableReactiveChannel<T, MessageId> {

    private final Producer<T> producer;

    public PulsarWritableReactiveChannel(Producer<T> producer) {
        this.producer = Objects.requireNonNull(producer, "producer");
    }


    @Override
    public Mono<MessageId> publish(T message) {
        return Mono.fromFuture(producer.sendAsync(message));
    }


    /**
     * Closes the producer, after the messages it has already accepted are sent.
     */
    @Override
    public void close() {
        try {
            producer.close();
        } catch (PulsarClientException e) {
            throw new UncheckedIOException(e);
        }
    }

}
