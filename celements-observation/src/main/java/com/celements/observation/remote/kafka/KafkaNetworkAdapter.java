package com.celements.observation.remote.kafka;

import static com.google.common.base.Preconditions.*;
import static java.nio.charset.StandardCharsets.*;
import static org.springframework.util.SerializationUtils.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.inject.Inject;
import javax.validation.constraints.NotNull;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.AcknowledgingMessageListener;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.SendResult;
import org.springframework.security.crypto.encrypt.BytesEncryptor;
import org.springframework.stereotype.Component;
import org.xwiki.observation.remote.NetworkAdapter;
import org.xwiki.observation.remote.RemoteEventData;

import com.google.common.base.Suppliers;

import one.util.streamex.EntryStream;

/**
 * {@link NetworkAdapter} implementation that broadcasts {@link RemoteEventData} via Apache Kafka.
 * <p>
 * Bootstrap servers, topic and client id are provided by {@link KafkaConfig}.
 * <p>
 * The Kafka producer initializes on the first outgoing event, allowing events during startup.
 * Call {@link #start(Consumer)} after application initialization to initialize the producer if
 * needed and start a single-threaded consumer. After {@link #stop()}, sending fails until an
 * explicit {@link #start(Consumer)}.
 * <p>
 * For loop prevention, outgoing messages include an {@code origin} header containing the
 * configured {@code clientId}. Incoming messages with the same {@code origin} are ignored.
 * <p>
 * The consumer implements at-most-once processing semantics by immediately acknowledging records,
 * even when deserialization fails.
 * <p>
 * If {@link KafkaConfig} provides a {@link BytesEncryptor}, message payloads are encrypted before
 * sending and decrypted on reception. The authenticated encryptor detects payload tampering and
 * provides confidentiality for payloads in transit and at rest outside the application process.
 */
@Component(KafkaNetworkAdapter.NAME)
@Lazy
public class KafkaNetworkAdapter implements NetworkAdapter {

  public static final String NAME = "kafka";

  private static final Logger LOGGER = LoggerFactory.getLogger(KafkaNetworkAdapter.class);

  private static final String KEY_EVENT = "event";
  private static final String KEY_ORIGIN = "origin";
  private static final String KEY_ENCRYPTED = "encrypted";
  private static final String KEY_HEALTH_PROBE = "health-probe";
  private static final String ENCRYPTION_VERSION = "v1";

  private final KafkaConfig config;

  private final Supplier<DefaultKafkaProducerFactory<String, byte[]>> producerFactory;
  private volatile KafkaTemplate<String, byte[]> producer;

  private final Supplier<DefaultKafkaConsumerFactory<String, byte[]>> consumerFactory;
  private volatile ConcurrentMessageListenerContainer<String, byte[]> consumer;

  private final Map<String, Instant> lastProbeByProducer = new ConcurrentHashMap<>();

  private final Supplier<Optional<BytesEncryptor>> encryptor;
  private boolean stopped;

  @Inject
  public KafkaNetworkAdapter(KafkaConfig kafkaConfig) {
    this.config = kafkaConfig;
    producerFactory = Suppliers.memoize(config::buildProducerFactory);
    consumerFactory = Suppliers.memoize(config::buildConsumerFactory);
    encryptor = Suppliers.memoize(config::buildEncryptor);
  }

  @Override
  public synchronized void start(Consumer<RemoteEventData> onRemoteEvent) {
    stopped = false;
    startProducer();
    startConsumer(onRemoteEvent);
  }

  private synchronized KafkaTemplate<String, byte[]> startProducer() {
    if (producer == null) {
      producer = new KafkaTemplate<>(producerFactory.get());
      LOGGER.info("startProducer - topic [{}]", config.getTopic());
    }
    return producer;
  }

  @NotNull
  private synchronized KafkaTemplate<String, byte[]> getProducer() {
    checkState(!stopped, "Kafka adapter is stopped");
    return (producer != null) ? producer : startProducer();
  }

  boolean isProducerRunning() {
    return producer != null;
  }

  private void startConsumer(Consumer<RemoteEventData> onRemoteEvent) {
    if (isConsumerRunning()) {
      return;
    }
    ContainerProperties props = new ContainerProperties(config.getTopic());
    props.setAckMode(AckMode.MANUAL_IMMEDIATE);
    AcknowledgingMessageListener<String, byte[]> listener;
    listener = (kafkaRecord, ack) -> receive(kafkaRecord, ack, onRemoteEvent);
    props.setMessageListener(listener);
    consumer = new ConcurrentMessageListenerContainer<>(consumerFactory.get(), props);
    lastProbeByProducer.clear();
    consumer.setConcurrency(1);
    consumer.start();
    LOGGER.info("startConsumer - topic [{}]", config.getTopic());
  }

  boolean isConsumerRunning() {
    // A running parent alone does not establish that its single consumer worker is running.
    var consumer = this.consumer;
    return (consumer != null) && consumer.isRunning() && consumer.isChildRunning();
  }

  @NotNull
  Map<String, Instant> lastProbeByProducer() {
    return Map.copyOf(lastProbeByProducer);
  }

  /** May block on Kafka metadata or buffer space; invoke off the request thread. */
  @NotNull
  CompletionStage<@NotNull SendResult<String, byte[]>> probeProducer() {
    var producer = this.producer;
    checkState(producer != null, "Kafka producer is not started");
    var record = new ProducerRecord<String, byte[]>(config.getTopic(), "observation", new byte[0]);
    record.headers().add(KEY_ORIGIN, config.getClientId().getBytes(UTF_8));
    record.headers().add(KEY_HEALTH_PROBE, new byte[] { 1 });
    return producer.send(record).completable();
  }

  @Override
  public void send(RemoteEventData remoteEvent) {
    var producer = getProducer();
    Map<String, String> headers = new HashMap<>();
    headers.put(KEY_EVENT, remoteEvent.getEvent().getClass().getSimpleName());
    // loop prevention
    headers.put(KEY_ORIGIN, config.getClientId());
    byte[] payload;
    try {
      payload = serialize(remoteEvent);
      var encryptor = this.encryptor.get().orElse(null);
      if (encryptor != null) {
        payload = encryptor.encrypt(payload);
        headers.put(KEY_ENCRYPTED, ENCRYPTION_VERSION);
      }
    } catch (Exception e) {
      LOGGER.error("Failed to serialize RemoteEventData; dropping message", e);
      return;
    }
    var kafkaRecord = new ProducerRecord<>(config.getTopic(), "observation", payload);
    EntryStream.of(headers)
        .mapValues(v -> v.getBytes(UTF_8))
        .mapKeyValue(RecordHeader::new)
        .forEach(kafkaRecord.headers()::add);
    producer.send(kafkaRecord).addCallback(
        result -> LOGGER.debug("sent to [{}]: {}", config.getTopic(), remoteEvent),
        exc -> LOGGER.error("send to [{}] failed: {}", config.getTopic(), remoteEvent, exc));
  }

  private void receive(ConsumerRecord<String, byte[]> kafkaRecord, Acknowledgment ack,
      Consumer<RemoteEventData> onRemoteEvent) {
    try {
      if (handleHealthProbe(kafkaRecord)) {
        return;
      }
      if (checkOrigin(kafkaRecord) && checkEncryption(kafkaRecord)) {
        extractEvent(kafkaRecord).ifPresent(onRemoteEvent::accept);
      }
    } catch (Exception e) {
      LOGGER.warn("receive - failed to process message: {}", kafkaRecord.timestamp(), e);
    } finally {
      ack.acknowledge(); // always acknowledge to avoid indefinite reprocessing
    }
  }

  private boolean handleHealthProbe(ConsumerRecord<String, byte[]> record) {
    if (record.headers().lastHeader(KEY_HEALTH_PROBE) == null) {
      return false;
    }
    var origin = record.headers().lastHeader(KEY_ORIGIN);
    if (origin != null && origin.value() != null && record.timestamp() >= 0) {
      var node = new String(origin.value(), UTF_8);
      var at = Instant.ofEpochMilli(record.timestamp());
      if (!node.isBlank() && !at.isAfter(Instant.now().plusSeconds(10))) {
        lastProbeByProducer.merge(node, at, (a, b) -> a.isAfter(b) ? a : b);
      }
    }
    return true;
  }

  private boolean checkOrigin(ConsumerRecord<String, byte[]> kafkaRecord) {
    var origin = Optional.ofNullable(kafkaRecord.headers().lastHeader(KEY_ORIGIN))
        .map(header -> new String(header.value(), UTF_8))
        .orElse("");
    if (config.getClientId().equals(origin)) {
      LOGGER.debug("receive - skipping loop message: {}", kafkaRecord.timestamp());
      return false;
    }
    return true;
  }

  private boolean checkEncryption(ConsumerRecord<String, byte[]> kafkaRecord) {
    var version = getEncryption(kafkaRecord);
    if (version.isPresent() && encryptor.get().isEmpty()) {
      LOGGER.warn("receive - no encryptor, unable to decrypt message: {}", kafkaRecord.timestamp());
      return false;
    } else if (version.isPresent() && !version.get().equals(ENCRYPTION_VERSION)) {
      LOGGER.warn("receive - unsupported encryption version {}, dropping message: {}",
          version.get(), kafkaRecord.timestamp());
      return false;
    }
    return true;
  }

  private Optional<String> getEncryption(ConsumerRecord<String, byte[]> kafkaRecord) {
    return Optional.ofNullable(kafkaRecord.headers().lastHeader(KEY_ENCRYPTED))
        .map(header -> new String(header.value(), UTF_8));
  }

  private Optional<RemoteEventData> extractEvent(ConsumerRecord<String, byte[]> kafkaRecord) {
    var isEncrypted = getEncryption(kafkaRecord).isPresent();
    var payload = kafkaRecord.value();
    if (isEncrypted) {
      try {
        payload = encryptor.get().orElseThrow().decrypt(payload);
      } catch (Exception e) {
        LOGGER.warn("receive - failed to decrypt message: {}", kafkaRecord.timestamp(), e);
        return Optional.empty();
      }
    }
    try {
      var remoteEvent = deserialize(payload);
      if (remoteEvent instanceof RemoteEventData) {
        LOGGER.debug("receive - from [{}]: {}", config.getTopic(), remoteEvent);
        return Optional.of((RemoteEventData) remoteEvent);
      } else {
        LOGGER.warn("receive - invalid remote message: {}", kafkaRecord.timestamp());
      }
    } catch (IllegalArgumentException | IllegalStateException e) {
      LOGGER.warn("receive - failed to deserialize data: {}", kafkaRecord.timestamp(), e);
    }
    return Optional.empty();
  }

  @Override
  public synchronized void stop() {
    stopped = true;
    LOGGER.info("stop - topic [{}]", config.getTopic());
    try {
      var consumer = this.consumer;
      if (consumer != null) {
        consumer.stop();
      }
    } finally {
      producer = null;
      consumer = null;
      lastProbeByProducer.clear();
    }
  }
}
