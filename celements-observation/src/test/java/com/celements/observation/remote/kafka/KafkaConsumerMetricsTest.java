package com.celements.observation.remote.kafka;

import static org.easymock.EasyMock.*;
import static org.junit.Assert.*;

import java.time.Instant;
import java.util.Map;

import org.junit.Test;

import com.celements.common.test.AbstractBaseComponentTest;

public class KafkaConsumerMetricsTest extends AbstractBaseComponentTest {

  @Test
  public void test_metrics_lastProbePerProducer() throws Exception {
    registerComponentMocks(KafkaNetworkAdapter.class);
    var metrics = getBeanFactory().getBean(KafkaConsumerMetrics.class);
    expect(getMock(KafkaNetworkAdapter.class).lastProbeByProducer()).andReturn(
        Map.of("a", Instant.ofEpochMilli(2000), "b", Instant.ofEpochMilli(1500)));

    replayDefault();
    var samples = metrics.metrics().toList();
    assertEquals(2, samples.size());
    assertEquals("celements_kafka_consumer_last_probe_timestamp_seconds",
        samples.get(0).gauge().name());
    assertEquals(Map.of("producer", "a"), samples.get(0).labels());
    assertEquals(2.0, samples.get(0).value(), 0.0);
    assertEquals(Map.of("producer", "b"), samples.get(1).labels());
    assertEquals(1.5, samples.get(1).value(), 0.0);
    verifyDefault();
  }
}
