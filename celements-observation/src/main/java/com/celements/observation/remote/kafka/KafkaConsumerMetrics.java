package com.celements.observation.remote.kafka;

import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import javax.inject.Inject;
import javax.validation.constraints.NotNull;

import org.springframework.stereotype.Component;

import com.celements.health.MetricsProvider;

import one.util.streamex.EntryStream;

@Component
public class KafkaConsumerMetrics implements MetricsProvider {

  private static final Gauge LAST_PROBE = new Gauge(
      "celements_kafka_consumer_last_probe_timestamp_seconds",
      "Latest consumed Kafka probe record timestamp per producer.");

  private final KafkaNetworkAdapter adapter;

  @Inject
  public KafkaConsumerMetrics(KafkaNetworkAdapter adapter) {
    this.adapter = adapter;
  }

  @Override
  @NotNull
  public Stream<Metric> metrics() {
    return EntryStream.of(new TreeMap<>(adapter.lastProbeByProducer()))
        .mapKeyValue((producer, at) -> LAST_PROBE.sample(
            Map.of("producer", producer), at.toEpochMilli() / 1000.0));
  }
}
