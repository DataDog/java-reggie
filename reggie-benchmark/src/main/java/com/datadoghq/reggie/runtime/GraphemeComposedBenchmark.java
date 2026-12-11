/*
 * Copyright 2026-Present Datadog, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.datadoghq.reggie.runtime;

import com.datadoghq.reggie.Reggie;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Benchmarks composed extended grapheme cluster ({@code \X}) patterns against {@code
 * java.util.regex} and {@link JavaRegexFallbackMatcher}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class GraphemeComposedBenchmark {

  @Param({"LITERAL_WRAP", "CAPTURE_WRAP", "QUANTIFIED_FULL", "KEY_VALUE"})
  public String scenario;

  @Param({"ASCII", "EMOJI", "DECOMPOSED"})
  public String corpus;

  private String input;
  private ReggieMatcher nativeMatcher;
  private ReggieMatcher fallbackMatcher;
  private Pattern jdkPattern;
  private Matcher jdkMatcher;
  private final int[] bounds = new int[2];
  private boolean fullMatchMode;

  @Setup(Level.Trial)
  public void setup() {
    String cluster =
        switch (corpus) {
          case "ASCII" -> "a";
          case "EMOJI" -> "\uD83D\uDC69\u200D\uD83D\uDCBB";
          case "DECOMPOSED" -> "e\u0301";
          default -> throw new IllegalArgumentException("Unknown corpus: " + corpus);
        };

    String regex;
    switch (scenario) {
      case "LITERAL_WRAP" -> {
        regex = "foo: \\X bar";
        input = ("prefix " + "foo: " + cluster + " bar ").repeat(16);
        fullMatchMode = false;
      }
      case "CAPTURE_WRAP" -> {
        regex = "foo: (\\X) bar";
        input = ("prefix " + "foo: " + cluster + " bar ").repeat(16);
        fullMatchMode = false;
      }
      case "QUANTIFIED_FULL" -> {
        regex = "^\\X+$";
        input = cluster.repeat(64);
        fullMatchMode = true;
      }
      case "KEY_VALUE" -> {
        regex = "^key=(\\X{1,16})$";
        input = "key=" + cluster.repeat(12);
        fullMatchMode = true;
      }
      default -> throw new IllegalArgumentException("Unknown scenario: " + scenario);
    }

    nativeMatcher = Reggie.compile(regex);
    if (nativeMatcher.isJdkFallback()) {
      throw new IllegalStateException("Native benchmark requires a supported executing JDK");
    }
    fallbackMatcher = new JavaRegexFallbackMatcher(regex);
    jdkPattern = Pattern.compile(regex);
    jdkMatcher = jdkPattern.matcher(input);
    verifyParity();
  }

  private void verifyParity() {
    if (fullMatchMode) {
      boolean expected = jdkPattern.matcher(input).matches();
      if (nativeMatcher.matches(input) != expected || fallbackMatcher.matches(input) != expected) {
        throw new IllegalStateException("matches() mismatch for " + scenario + "/" + corpus);
      }
      return;
    }

    Matcher expected = jdkPattern.matcher(input);
    int from = 0;
    while (expected.find()) {
      if (!nativeMatcher.findBoundsFrom(input, from, bounds)
          || bounds[0] != expected.start()
          || bounds[1] != expected.end()) {
        throw new IllegalStateException("findBoundsFrom mismatch for " + scenario + "/" + corpus);
      }
      if (!fallbackMatcher.findBoundsFrom(input, from, bounds)
          || bounds[0] != expected.start()
          || bounds[1] != expected.end()) {
        throw new IllegalStateException("fallback mismatch for " + scenario + "/" + corpus);
      }
      from = bounds[1];
    }
    if (nativeMatcher.findBoundsFrom(input, from, bounds)) {
      throw new IllegalStateException("extra native match for " + scenario + "/" + corpus);
    }
  }

  @Benchmark
  public long nativeReggie() {
    if (fullMatchMode) {
      return nativeMatcher.matches(input) ? 1L : 0L;
    }
    long checksum = 0;
    int from = 0;
    while (nativeMatcher.findBoundsFrom(input, from, bounds)) {
      checksum += bounds[1] - bounds[0];
      from = bounds[1];
    }
    return checksum;
  }

  @Benchmark
  public long jdkReusedMatcher() {
    jdkMatcher.reset(input);
    if (fullMatchMode) {
      return jdkMatcher.matches() ? 1L : 0L;
    }
    long checksum = 0;
    while (jdkMatcher.find()) {
      checksum += jdkMatcher.end() - jdkMatcher.start();
    }
    return checksum;
  }

  @Benchmark
  public long explicitFallback() {
    if (fullMatchMode) {
      return fallbackMatcher.matches(input) ? 1L : 0L;
    }
    long checksum = 0;
    int from = 0;
    while (fallbackMatcher.findBoundsFrom(input, from, bounds)) {
      checksum += bounds[1] - bounds[0];
      from = bounds[1];
    }
    return checksum;
  }

  @Benchmark
  public void nativeRich(Blackhole bh) {
    if (fullMatchMode) {
      bh.consume(nativeMatcher.match(input));
      return;
    }
    int from = 0;
    MatchResult result;
    while ((result = nativeMatcher.findMatchFrom(input, from)) != null) {
      bh.consume(result);
      from = result.end();
    }
  }

  @Benchmark
  public void jdkRich(Blackhole bh) {
    jdkMatcher.reset(input);
    if (fullMatchMode) {
      if (jdkMatcher.matches()) {
        bh.consume(jdkMatcher.toMatchResult());
      }
      return;
    }
    while (jdkMatcher.find()) {
      bh.consume(jdkMatcher.toMatchResult());
    }
  }
}
