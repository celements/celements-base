package com.celements.health;

import static java.util.Objects.*;

import java.util.Map;
import java.util.stream.Stream;

import javax.validation.constraints.NotNull;

@FunctionalInterface
public interface MetricsProvider {

  /** Return a fresh stream of local measurements without blocking on external services. */
  @NotNull
  Stream<Metric> metrics();

  record Metric(@NotNull Gauge gauge, @NotNull Map<String, String> labels, double value) {

    public Metric {
      requireNonNull(gauge);
      labels = Map.copyOf(labels);
    }
  }

  record Gauge(@NotNull String name, @NotNull String help) {

    public Gauge {
      requireNonNull(name);
      requireNonNull(help);
    }

    @NotNull
    public Metric sample(@NotNull Map<String, String> labels, double value) {
      return new Metric(this, labels, value);
    }
  }
}
