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

import static org.objectweb.asm.Opcodes.*;

import com.datadoghq.reggie.ReggieFlags;
import com.datadoghq.reggie.ReggieOption;
import com.datadoghq.reggie.ReggieOptions;
import com.datadoghq.reggie.UnsupportedPatternException;
import com.datadoghq.reggie.codegen.analysis.BackreferencePatternInfo;
import com.datadoghq.reggie.codegen.analysis.CaptureBoundaryAnalysis;
import com.datadoghq.reggie.codegen.analysis.CaptureProjection;
import com.datadoghq.reggie.codegen.analysis.ConcatGreedyGroupInfo;
import com.datadoghq.reggie.codegen.analysis.ConcatQuantifiedGroupsInfo;
import com.datadoghq.reggie.codegen.analysis.FallbackPatternDetector;
import com.datadoghq.reggie.codegen.analysis.FixedRepetitionBackrefInfo;
import com.datadoghq.reggie.codegen.analysis.GreedySuffixInfo;
import com.datadoghq.reggie.codegen.analysis.LinearPatternInfo;
import com.datadoghq.reggie.codegen.analysis.LinearTokenSequencePlan;
import com.datadoghq.reggie.codegen.analysis.OptionalGroupBackrefInfo;
import com.datadoghq.reggie.codegen.analysis.PatternAnalyzer;
import com.datadoghq.reggie.codegen.analysis.PatternCategorizer;
import com.datadoghq.reggie.codegen.analysis.PinnedBackreferenceInfo;
import com.datadoghq.reggie.codegen.analysis.QuantifiedGroupInfo;
import com.datadoghq.reggie.codegen.analysis.RecursiveDescentChoiceAnalysis;
import com.datadoghq.reggie.codegen.analysis.RequiredLiteralAnalyzer;
import com.datadoghq.reggie.codegen.analysis.SpecializedOptionalGroupInfo;
import com.datadoghq.reggie.codegen.analysis.StrategyJdkClassifier;
import com.datadoghq.reggie.codegen.analysis.StructuralHash;
import com.datadoghq.reggie.codegen.analysis.VariableCaptureBackrefInfo;
import com.datadoghq.reggie.codegen.ast.RegexNode;
import com.datadoghq.reggie.codegen.automaton.BacktrackSupport;
import com.datadoghq.reggie.codegen.automaton.GlushkovAutomaton;
import com.datadoghq.reggie.codegen.automaton.NFA;
import com.datadoghq.reggie.codegen.automaton.ThompsonBuilder;
import com.datadoghq.reggie.codegen.codegen.BackreferenceBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.BitParallelGlushkovBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.BitStateBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.BoundedQuantifierBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.ConcatGreedyGroupBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.ConcatQuantifiedGroupsBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.CountingGlushkovBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.DFASwitchBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.DFATableBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.DFAUnrolledBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.DeterministicChainBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.FixedRepetitionBackrefBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.FixedSequenceBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.GreedyCharClassBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.GreedySuffixBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.LazyDFABytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.LinearPatternBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.LiteralAlternationTrieGenerator;
import com.datadoghq.reggie.codegen.codegen.MultiGroupGreedyBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.NFABytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.OnePassBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.OptionalGroupBackrefBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.PinnedBackreferenceBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.QuantifiedGroupBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.RecursiveDescentBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.SpecializedOptionalGroupBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.StatelessLoopBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.SuffixSequenceBytecodeGenerator;
import com.datadoghq.reggie.codegen.codegen.VariableCaptureBackrefBytecodeGenerator;
import com.datadoghq.reggie.codegen.parsing.GroupCounter;
import com.datadoghq.reggie.codegen.parsing.PatternLexer;
import com.datadoghq.reggie.codegen.parsing.RegexParser;
import java.io.PrintWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.SoftReference;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.regex.PatternSyntaxException;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassTooLargeException;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.util.TraceClassVisitor;

/**
 * Runtime compiler for regex patterns. Generates optimized bytecode at runtime and loads as hidden
 * classes (Java 21+). Thread-safe with two-level caching: - Level 1: compilation key → matcher
 * instance (fast path) - Level 2: Structural hash → generated class (deduplication)
 */
public class RuntimeCompiler {

  private static final Logger LOG = Logger.getLogger(RuntimeCompiler.class.getName());

  // Level 1: Structural compilation identity → matcher instance (fast path for exact matches).
  // Patterns with mutable match state are NOT stored here; they use NFA_CLASS_CACHE instead.
  private static final ConcurrentHashMap<CompilationKey, ReggieMatcher> PATTERN_CACHE =
      new ConcurrentHashMap<>();

  // User-keyed entries from cached(key, ...); a namespace separate from PATTERN_CACHE so a user key
  // never aliases a pattern compiled by compile().
  private static final ConcurrentHashMap<String, UserEntry> USER_CACHE = new ConcurrentHashMap<>();

  /** Immutable runtime compilation identity; pattern-side NUL remains ordinary pattern data. */
  private record CompilationKey(String pattern, int flags, List<ReggieOption> enabledOptions) {
    private CompilationKey {
      enabledOptions = List.copyOf(enabledOptions);
    }
  }

  /** A cached(key, ...) entry: the engine key identifies its pattern, flags, and options. */
  private record UserEntry(String pattern, CompilationKey engineKey, ReggieMatcher matcher) {}

  /**
   * Factory for NFA-backed matchers. Encapsulates the compiled class and the name map so that each
   * compile() call can produce a fully-enriched fresh instance without re-parsing the pattern.
   */
  private static final class NfaMatcherFactory {
    final Class<? extends ReggieMatcher> matcherClass;
    final Map<String, Integer> nameMap;
    final boolean nativeRichApi;

    NfaMatcherFactory(
        Class<? extends ReggieMatcher> matcherClass,
        Map<String, Integer> nameMap,
        boolean nativeRichApi) {
      this.matcherClass = matcherClass;
      this.nameMap = nameMap;
      this.nativeRichApi = nativeRichApi;
    }

    ReggieMatcher newInstance(String pattern) {
      ReggieMatcher m = instantiateFromClassUnchecked(matcherClass, pattern);
      if (nativeRichApi) {
        m.markNativeRichApi();
      }
      if (!nameMap.isEmpty()) {
        m.setNameToIndex(nameMap);
        if (!m.embedsNameMap()) {
          m = new NameEnrichingMatcher(m);
        }
      }
      return m;
    }
  }

  // Level 1b: Compilation key → matcher factory for strategies with mutable match state
  // (MatchingStrategy#hasMutableMatchState). Their matchers mutate instance fields
  // (currentStates, nextStates, epsilonProcessed, configGroupStarts, lazyFindMode) during
  // matching, so a single shared instance cannot be used concurrently.
  // We cache a factory here that produces a fresh enriched instance on every compile() call.
  private static final ConcurrentHashMap<CompilationKey, NfaMatcherFactory> NFA_CLASS_CACHE =
      new ConcurrentHashMap<>();

  /**
   * Cached entry for PIKEVM_CAPTURE patterns: holds the immutable NFA and the compile-time name map
   * so that every compile() call can produce a correctly-enriched fresh PikeVMMatcher without
   * re-parsing the pattern.
   */
  private static final class PikeVMEntry {
    final NFA nfa;
    final Map<String, Integer> nameMap;
    // NFA-derived DFA setup shared across every matcher this entry produces. Held through a
    // SoftReference: each DfaBundle eagerly allocates fixed-capacity LazyDFACache backing arrays
    // (~36 KiB per cache on compressed-oops heaps, ~70 KiB without; several MiB once populated), so
    // keeping one strongly per cached pattern
    // would let a high-cardinality pattern workload exhaust the heap through the otherwise
    // long-lived PIKEVM_NFA_CACHE. Soft retention keeps the sharing benefit while memory is
    // plentiful and lets the GC evict under pressure; the build is deterministic (a pure function
    // of the NFA), so a rebuilt or concurrently duplicated bundle is equivalent. Matchers copy the
    // bundle's fields into their own final state (see PikeVMMatcher's constructor), so eviction
    // never affects live matcher instances.
    private volatile SoftReference<PikeVMMatcher.DfaBundle> dfaBundle;

    PikeVMEntry(NFA nfa, Map<String, Integer> nameMap) {
      this.nfa = nfa;
      this.nameMap = nameMap;
    }

    ReggieMatcher newMatcher(String pattern) {
      SoftReference<PikeVMMatcher.DfaBundle> ref = dfaBundle;
      PikeVMMatcher.DfaBundle bundle = ref != null ? ref.get() : null;
      if (bundle == null) {
        bundle = new PikeVMMatcher.DfaBundle(nfa);
        dfaBundle = new SoftReference<>(bundle);
      }
      ReggieMatcher m = new PikeVMMatcher(nfa, pattern, bundle);
      if (!nameMap.isEmpty()) {
        m.setNameToIndex(nameMap);
        if (!m.embedsNameMap()) {
          m = new NameEnrichingMatcher(m);
        }
      }
      return m;
    }
  }

  // Level 1c: Compilation key → PikeVMEntry for PIKEVM_CAPTURE patterns.
  // PikeVMMatcher carries mutable per-call buffers and must be freshly instantiated on every
  // compile() call; only the NFA (immutable after construction) and the name map are cached.
  private static final ConcurrentHashMap<CompilationKey, PikeVMEntry> PIKEVM_NFA_CACHE =
      new ConcurrentHashMap<>();

  // compilePikeVm() entries, keyed by the bare generated-stub pattern. Separate from the
  // structurally keyed PIKEVM_NFA_CACHE so a stub call cannot alter normal compile() routing.
  private static final ConcurrentHashMap<String, PikeVMEntry> STUB_PIKEVM_CACHE =
      new ConcurrentHashMap<>();

  /**
   * Cached entry for patterns run on {@link BackrefBacktrackMatcher} (counted-loop-lowered, generic
   * backreference and lookaround patterns): immutable NFA + name map. BackrefBacktrackMatcher is
   * stateless per call (all instance state is final; per-call search structures live in a
   * per-thread workspace), but we keep the PikeVM cache shape — fresh matcher per compile, shared
   * NFA — for consistency and to leave room for per-call buffers later. {@code dfaMatcher} is the
   * optional stateless captureless DFA half (see {@link #backtrackDfaHalf}): when present, each
   * matcher is a {@link HybridMatcher} whose DFA answers the boolean methods and whose backtracker
   * computes the spans.
   */
  private static final class BacktrackEntry {
    final NFA nfa;
    final ReggieMatcher dfaMatcher; // shared; null when the pattern has no DFA half
    final Map<String, Integer> nameMap;

    BacktrackEntry(NFA nfa, Map<String, Integer> nameMap) {
      this(nfa, null, nameMap);
    }

    BacktrackEntry(NFA nfa, ReggieMatcher dfaMatcher, Map<String, Integer> nameMap) {
      this.nfa = nfa;
      this.dfaMatcher = dfaMatcher;
      this.nameMap = nameMap;
    }

    ReggieMatcher newMatcher(String pattern) {
      ReggieMatcher m = new BackrefBacktrackMatcher(nfa, pattern);
      if (dfaMatcher != null) {
        m = new HybridMatcher(pattern, dfaMatcher, m);
      }
      if (!nameMap.isEmpty()) {
        m.setNameToIndex(nameMap);
        if (!m.embedsNameMap()) {
          m = new NameEnrichingMatcher(m);
        }
      }
      return m;
    }
  }

  // Runtime BackrefBacktrackMatcher entries use structural compilation identity exclusively.
  private static final ConcurrentHashMap<CompilationKey, BacktrackEntry> BACKTRACK_NFA_CACHE =
      new ConcurrentHashMap<>();

  // Annotation-stub backtracker entries are keyed by the generated stub's bare pattern contract.
  private static final ConcurrentHashMap<String, BacktrackEntry> STUB_BACKTRACK_NFA_CACHE =
      new ConcurrentHashMap<>();

  /**
   * Cached entry for hybrid patterns: the pieces needed to build a fresh {@link HybridMatcher} per
   * compile() call. The generated DFA half is stateless (all per-call state lives in locals) and is
   * shared; the NFA half (PikeVM/BitState — mutable per-call buffers; generated OPTIMIZED_NFA —
   * instance state) is rebuilt per call, matching the fresh-instance contract PikeVM/BitState
   * patterns already keep (see the compile() post-compilation fixups).
   */
  private static final class HybridEntry {
    final ReggieMatcher dfaMatcher; // shared; null when the oversized dfa-half was dropped
    final NFA captureNfa; // immutable NFA for the PikeVM/BitState half
    final PatternAnalyzer.MatchingStrategyResult originalResult;
    final Class<? extends ReggieMatcher>
        nfaHalfClass; // OPTIMIZED_NFA half; null for PikeVM/BitState
    final boolean pruned; // dfa-half carries leftmost-first pruning
    final Map<String, Integer> nameMap;
    // NFA-half bundles, soft-held and shared across matchers this entry produces — the same
    // bounded-retention contract as PikeVMEntry/BitStateEntry (fixed-capacity LazyDFACache
    // arrays; deterministic rebuild after eviction). Without this, every compile() of a hybrid
    // pattern allocates a private bundle for its PikeVM/BitState half. The BitState bundle is
    // the full NFA-derived setup (tables, greedy-loop shapes, prefilter, reject bundle with its
    // LazyDFACache/NfaStep); the build is a deterministic function of the NFA, and live matchers
    // pin their bundle via BitStateMatcher.sourceBundle, so eviction never affects them.
    private volatile SoftReference<PikeVMMatcher.DfaBundle> pikeVmBundle;
    private volatile SoftReference<BitStateMatcher.Bundle> bitStateBundle;

    HybridEntry(
        ReggieMatcher dfaMatcher,
        NFA captureNfa,
        PatternAnalyzer.MatchingStrategyResult originalResult,
        Class<? extends ReggieMatcher> nfaHalfClass,
        boolean pruned,
        Map<String, Integer> nameMap) {
      this.dfaMatcher = dfaMatcher;
      this.captureNfa = captureNfa;
      this.originalResult = originalResult;
      this.nfaHalfClass = nfaHalfClass;
      this.pruned = pruned;
      this.nameMap = nameMap;
    }

    ReggieMatcher newMatcher(String pattern) throws Exception {
      ReggieMatcher nfaMatcher =
          nfaHalfClass != null
              ? nfaHalfClass.getDeclaredConstructor(String.class).newInstance(pattern)
              : newHybridNfaHalf(pattern);
      ReggieMatcher m =
          dfaMatcher == null
              ? nfaMatcher
              : new HybridMatcher(pattern, dfaMatcher, nfaMatcher, pruned);
      if (!nameMap.isEmpty()) {
        m.setNameToIndex(nameMap);
        if (!m.embedsNameMap()) {
          m = new NameEnrichingMatcher(m);
        }
      }
      return m;
    }

    PikeVMMatcher.DfaBundle pikeVmBundle() {
      SoftReference<PikeVMMatcher.DfaBundle> ref = pikeVmBundle;
      PikeVMMatcher.DfaBundle bundle = ref != null ? ref.get() : null;
      if (bundle == null) {
        bundle = new PikeVMMatcher.DfaBundle(captureNfa);
        pikeVmBundle = new SoftReference<>(bundle);
      }
      return bundle;
    }

    /**
     * The full shared BitState setup bundle for the capture NFA, rebuilding it after eviction. The
     * build is a deterministic function of the NFA, so a concurrently duplicated bundle is
     * equivalent (see {@link BitStateMatcher.Bundle}).
     */
    BitStateMatcher.Bundle bitStateBundle() {
      SoftReference<BitStateMatcher.Bundle> ref = bitStateBundle;
      BitStateMatcher.Bundle bundle = ref != null ? ref.get() : null;
      if (bundle == null) {
        bundle = new BitStateMatcher.Bundle(captureNfa);
        bitStateBundle = new SoftReference<>(bundle);
      }
      return bundle;
    }

    /** Mirrors the standalone engine choice for the NFA half (BitState for BITSTATE originals). */
    private ReggieMatcher newHybridNfaHalf(String pattern) throws Exception {
      if (originalResult.strategy == PatternAnalyzer.MatchingStrategy.BITSTATE_CAPTURE) {
        ReggieMatcher laurikari =
            LaurikariDfaSupport.tryCreate(
                captureNfa, pattern, captureNfa.getGroupCount(), originalResult.usePosixLastMatch);
        return new BitStateMatcher(captureNfa, pattern, laurikari, bitStateBundle());
      }
      return new PikeVMMatcher(captureNfa, pattern, pikeVmBundle());
    }
  }

  // Hybrid patterns: entry cache so compile() can return a fresh matcher per call. Hybrids carry
  // a mutable nfa-half and must never be shared through the L1 pattern cache (see HybridEntry).
  private static final ConcurrentHashMap<CompilationKey, HybridEntry> HYBRID_CACHE =
      new ConcurrentHashMap<>();

  /**
   * Cached entry for BITSTATE_CAPTURE patterns: holds the immutable NFA and the compile-time name
   * map so that every compile() call can produce a correctly-enriched fresh {@code BitStateMatcher}
   * without re-parsing the pattern. Parallel to {@link PikeVMEntry} rather than a generalization of
   * it (see doc/2026-07-03-bitstate-capture-engine-design.md, P1 decision: smaller diff, zero risk
   * to existing PikeVM caching).
   */
  private static final class BitStateEntry {
    final NFA nfa;
    final Map<String, Integer> nameMap;
    final boolean usePosixLastMatch;
    // NFA-derived BitState setup shared by every matcher this entry produces (tables, greedy-loop
    // shapes, single-first-ASCII prefilter, and the reject-DFA bundle with its LazyDFACache and
    // NfaStep). Soft-held for the same bounded-retention reason PikeVMEntry soft-holds its
    // DfaBundle (fixed-capacity LazyDFACache arrays): the build is a deterministic function of the
    // NFA, so a rebuilt or concurrently duplicated bundle is equivalent, and live matchers pin
    // their bundle via BitStateMatcher.sourceBundle, so eviction never affects them.
    // Matcher-written state (buffers, stacks, visited, counters, Laurikari/fallback instances)
    // stays per matcher.
    private volatile SoftReference<BitStateMatcher.Bundle> bundle;

    BitStateEntry(NFA nfa, Map<String, Integer> nameMap, boolean usePosixLastMatch) {
      this.nfa = nfa;
      this.nameMap = nameMap;
      this.usePosixLastMatch = usePosixLastMatch;
    }

    /**
     * The full shared BitState setup bundle, rebuilding it after eviction. The build is a
     * deterministic function of the NFA, so a concurrently duplicated bundle is equivalent (see
     * {@link BitStateMatcher.Bundle}).
     */
    BitStateMatcher.Bundle bundle() {
      SoftReference<BitStateMatcher.Bundle> ref = bundle;
      BitStateMatcher.Bundle b = ref != null ? ref.get() : null;
      if (b == null) {
        b = new BitStateMatcher.Bundle(nfa);
        bundle = new SoftReference<>(b);
      }
      return b;
    }

    ReggieMatcher newMatcher(String pattern) {
      // Phase 2 Task 2.1 (Option A, doc/2026-07-10-tdfa-capture-engine-impl-plan.md §4): try the
      // TDFA capture engine before BitStateMatcher's own BUDGET_CELLS-overflow call falls all the
      // way through to PikeVMMatcher. null when LaurikariEligibility rejects this pattern.
      ReggieMatcher laurikari =
          LaurikariDfaSupport.tryCreate(nfa, pattern, nfa.getGroupCount(), usePosixLastMatch);
      ReggieMatcher m = new BitStateMatcher(nfa, pattern, laurikari, bundle());
      if (!nameMap.isEmpty()) {
        if (laurikari != null) {
          laurikari.setNameToIndex(nameMap);
        }
        m.setNameToIndex(nameMap);
        if (!m.embedsNameMap()) {
          m = new NameEnrichingMatcher(m);
        }
      }
      return m;
    }
  }

  // Level 1d: Compilation key → BitStateEntry for BITSTATE_CAPTURE patterns.
  // BitStateMatcher carries mutable per-call buffers and must be freshly instantiated on every
  // compile() call; only the NFA (immutable after construction) and the name map are cached.
  private static final ConcurrentHashMap<CompilationKey, BitStateEntry> BITSTATE_NFA_CACHE =
      new ConcurrentHashMap<>();

  /**
   * Cached entry for patterns routed to {@link OverJitSplitMatcher} (see {@link #overJitNative}):
   * holds the NFA, the compile-time name map, and the JDK half. The JDK half is built once and
   * shared by every matcher this entry produces; each compile() call gets a fresh {@link
   * LaurikariDfaMatcher} find half, because that matcher writes its DFA caches while matching.
   */
  private static final class OverJitSplitEntry {
    final NFA nfa;
    final int groupCount;
    final Map<String, Integer> nameMap;
    final ReggieMatcher wholeHalf;

    OverJitSplitEntry(
        NFA nfa, int groupCount, Map<String, Integer> nameMap, ReggieMatcher wholeHalf) {
      this.nfa = nfa;
      this.groupCount = groupCount;
      this.nameMap = nameMap;
      this.wholeHalf = wholeHalf;
      if (!nameMap.isEmpty()) {
        wholeHalf.setNameToIndex(nameMap);
      }
    }

    ReggieMatcher newMatcher(String pattern) {
      ReggieMatcher findHalf = new LaurikariDfaMatcher(nfa, pattern, groupCount);
      if (!nameMap.isEmpty()) {
        findHalf.setNameToIndex(nameMap);
      }
      return new OverJitSplitMatcher(pattern, findHalf, wholeHalf);
    }
  }

  // L1 cache key (see cacheKeyFor/cacheKeyForFlags) → OverJitSplitEntry. Like BITSTATE_NFA_CACHE,
  // it keeps the mutable find half out of the L1 pattern cache: compile() returns a fresh matcher
  // per call.
  private static final ConcurrentHashMap<CompilationKey, OverJitSplitEntry> OVER_JIT_SPLIT_CACHE =
      new ConcurrentHashMap<>();

  // Level 2: Structural hash → generated class (deduplication for similar patterns).
  // Key is Long (64-bit) to make birthday collisions essentially impossible across large pattern
  // sets; an int key was observed to cause structural-cache false-hits with wrong match semantics.
  // Each entry also carries an INDEPENDENT verification hash so a hit can be confirmed before reuse
  // (verify-on-hit): if the verification differs, the 64-bit key collided across structurally
  // distinct patterns, and we regenerate the correct class rather than return a wrong matcher.
  private static final ConcurrentHashMap<Long, CachedStructure> STRUCTURE_CACHE =
      new ConcurrentHashMap<>();

  /** A cached generated class plus the independent verification hash of its structure. */
  private static final class CachedStructure {
    final Class<? extends ReggieMatcher> clazz;
    final long verify;
    // Largest method in bytecodes at generation time, so the JIT size gate can also apply on
    // cache hits (see compileInternal step 6).
    final int largestMethodBytecodes;

    CachedStructure(Class<? extends ReggieMatcher> clazz, long verify, int largestMethodBytecodes) {
      this.clazz = clazz;
      this.verify = verify;
      this.largestMethodBytecodes = largestMethodBytecodes;
    }
  }

  // Fires once if a structural-cache key collision is ever detected at runtime (verify mismatch),
  // so the (astronomically rare) event is observable rather than silent.
  private static final java.util.concurrent.atomic.AtomicBoolean STRUCT_COLLISION_WARNED =
      new java.util.concurrent.atomic.AtomicBoolean(false);

  // Lookup for hidden class definition (Java 21+)
  private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

  /**
   * Compile pattern with automatic cache key (pattern string). Thread-safe: uses computeIfAbsent to
   * avoid duplicate compilation.
   *
   * @param pattern the regex pattern string
   * @return compiled matcher
   * @throws PatternSyntaxException if pattern is invalid
   */
  public static ReggieMatcher compile(String pattern) {
    return compile(pattern, ReggieOptions.DEFAULT);
  }

  /** Compile a pattern with supported {@link ReggieFlags}. */
  public static ReggieMatcher compile(String pattern, int flags) {
    return compile(pattern, flags, ReggieOptions.DEFAULT);
  }

  /** Compile a pattern with supported {@link ReggieFlags} and engine compilation options. */
  public static ReggieMatcher compile(String pattern, int flags, ReggieOptions options) {
    if (flags == 0) {
      return compile(pattern, options);
    }
    String normalizedPattern = normalizePatternFlags(pattern, flags);
    return compile(
        normalizedPattern,
        options,
        cacheKeyForFlags(pattern, flags, options),
        pattern,
        () -> LinearTokenSequenceAdmission.forFlags(pattern, flags));
  }

  /** Compile pattern with runtime compilation options. */
  public static ReggieMatcher compile(String pattern, ReggieOptions options) {
    return compile(
        pattern,
        options,
        cacheKeyFor(pattern, options),
        pattern,
        () -> LinearTokenSequenceAdmission.forSource(pattern));
  }

  private static ReggieMatcher compile(
      String pattern,
      ReggieOptions options,
      CompilationKey cacheKey,
      String reportedPattern,
      java.util.function.Supplier<LinearTokenSequenceAdmission> linearTokenSequenceAdmission) {
    setTotalCompileDeadline();
    try {
      return compileWithDeadline(
          pattern, options, cacheKey, reportedPattern, linearTokenSequenceAdmission);
    } finally {
      clearTotalCompileDeadline();
    }
  }

  private static ReggieMatcher compileWithDeadline(
      String pattern,
      ReggieOptions options,
      CompilationKey cacheKey,
      String reportedPattern,
      java.util.function.Supplier<LinearTokenSequenceAdmission> linearTokenSequenceAdmission) {

    // Fast path: mutable-strategy patterns return a fresh matcher (see newMutableInstance).
    ReggieMatcher fresh = newMutableInstance(pattern, cacheKey);
    if (fresh != null) {
      return reportPattern(fresh, reportedPattern);
    }

    // Slow path: compile and cache the result.
    // compileInternal will populate NFA_CLASS_CACHE if the strategy is NFA-backed, in which case
    // the L1 entry is immediately removed so that subsequent calls hit the fast path above.
    // The reported pattern is set inside the mapping function so the instance published to
    // PATTERN_CACHE is already fully initialized and is never mutated again after publication.
    // Wrap at insert: L1-cached instances are shared across compile() calls (thread-safe engine
    // strategies), so the prefilter wrapper must be part of the cached instance to preserve the
    // same-instance contract. NFA-backed patterns never stay in L1 (removed below) and keep the
    // fresh-instance-per-call contract with a fresh wrapper per call.
    ReggieMatcher compiled =
        PATTERN_CACHE.computeIfAbsent(
            cacheKey,
            k ->
                reportPattern(
                    wrapCompiled(
                        compileInternal(pattern, options, k, linearTokenSequenceAdmission.get()),
                        pattern),
                    reportedPattern));

    // Post-compilation fixup: if compileInternal registered this pattern under a mutable
    // strategy, remove it from L1 and return a fresh matcher so callers never share mutable state.
    fresh = newMutableInstance(pattern, cacheKey);
    if (fresh != null) {
      PATTERN_CACHE.remove(cacheKey, compiled);
      return reportPattern(fresh, reportedPattern);
    }
    return compiled;
  }

  /**
   * Returns a fresh, prefilter-wrapped matcher when {@code engineKey} is registered under a
   * strategy whose matchers carry mutable per-call state, or {@code null} otherwise:
   *
   * <ul>
   *   <li>PIKEVM_CAPTURE ({@code PIKEVM_NFA_CACHE}) and BITSTATE_CAPTURE ({@code
   *       BITSTATE_NFA_CACHE}): mutable per-call buffers;
   *   <li>over-JIT-limit split matchers ({@code OVER_JIT_SPLIT_CACHE}): the Laurikari find half
   *       writes its DFA caches; only the JDK half instance is shared;
   *   <li>hybrids ({@code HYBRID_CACHE}): the nfa-half (PikeVM/BitState, or a generated NFA
   *       matcher) is mutable; only the stateless dfa-half instance is shared;
   *   <li>NFA-backed ({@code NFA_CLASS_CACHE}): generated NFA matchers mutate instance fields, so a
   *       factory is cached and a new instance is created per call.
   * </ul>
   */
  private static ReggieMatcher newMutableInstance(String pattern, CompilationKey engineKey) {
    PikeVMEntry pikevmEntry = PIKEVM_NFA_CACHE.get(engineKey);
    if (pikevmEntry != null) {
      return wrapCompiled(pikevmEntry.newMatcher(pattern), pattern);
    }
    BitStateEntry bitStateEntry = BITSTATE_NFA_CACHE.get(engineKey);
    if (bitStateEntry != null) {
      return wrapCompiled(bitStateEntry.newMatcher(pattern), pattern);
    }
    OverJitSplitEntry splitEntry = OVER_JIT_SPLIT_CACHE.get(engineKey);
    if (splitEntry != null) {
      return wrapCompiled(splitEntry.newMatcher(pattern), pattern);
    }
    HybridEntry hybridEntry = HYBRID_CACHE.get(engineKey);
    if (hybridEntry != null) {
      return wrapCompiled(newHybridMatcher(hybridEntry, pattern), pattern);
    }
    NfaMatcherFactory factory = NFA_CLASS_CACHE.get(engineKey);
    if (factory != null) {
      return wrapCompiled(factory.newInstance(pattern), pattern);
    }
    return null;
  }

  /**
   * Required-literal fact per pattern string, computed once. Null when no usable (>=2 char) literal
   * exists. Guards the rejection prefilter wrap so the fast paths pay only one map hit.
   */
  private record PrefilterFact(String literal, boolean asciiCaseInsensitive) {}

  // Sentinel for "analyzed, no usable fact" — computeIfAbsent keeps nulls out of the map, and an
  // uncached miss would re-run the parse+analysis on every compile() of the pattern. The empty
  // literal makes wrapCompiled treat it as absent.
  private static final PrefilterFact NO_FACT = new PrefilterFact("", false);

  private static final java.util.concurrent.ConcurrentHashMap<String, PrefilterFact> LITERAL_CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static PrefilterFact computeRequiredLiteral(String pattern) {
    try {
      // Leading global (?i): the parser bakes case folding into char classes, so cased literals
      // never surface as AST facts. Extract from the pattern with the leading (?i) stripped and
      // scan the fact ASCII case-insensitively instead. Java (?i) without (?u) folds ASCII only,
      // so the scan is exact (not merely conservative) as long as every cased fact char is ASCII —
      // guarded below. Scoped (?i:...) groups inside survive the strip and stay folded in the AST,
      // so their chars simply contribute no fact letters; the case-insensitive scan is the
      // permissive side for any chars that were case-sensitive in the stripped parse.
      if (isCaseInsensitive(pattern)) {
        // Only strip the leading (?i) the flag check validated (never a mid-pattern one).
        String head = pattern.startsWith("^") ? "^" : "";
        String rest = pattern.substring(head.length());
        if (rest.startsWith("(?i)")) {
          String strippedPattern = head + rest.substring(4);
          try {
            String fact =
                RequiredLiteralAnalyzer.longestLiteral(
                    new RegexParser().parse(strippedPattern), false);
            if (fact != null && fact.length() >= 2 && allCasedCharsAscii(fact)) {
              return new PrefilterFact(fact, true);
            }
            // No multi-char ci fact — a 1-char fact still rejects when scanned case-insensitively
            String ciChar =
                RequiredLiteralAnalyzer.requiredChar(
                    new RegexParser().parse(strippedPattern), false);
            if (ciChar != null && allCasedCharsAscii(ciChar)) {
              return new PrefilterFact(ciChar, true);
            }
          } catch (Exception ignored) {
            // stripped parse failed: fall through to the original AST path
          }
        }
      }
      RegexNode ast = new RegexParser().parse(pattern);
      boolean ci = isCaseInsensitive(pattern);
      String fact = RequiredLiteralAnalyzer.longestLiteral(ast, ci);
      if (fact != null) {
        return new PrefilterFact(fact, false);
      }
      // 1-char required fact as last resort: absence falsifies every match.
      String ch = RequiredLiteralAnalyzer.requiredChar(ast, ci);
      return ch == null ? NO_FACT : new PrefilterFact(ch, false);
    } catch (Exception e) {
      return NO_FACT; // refused pattern: other paths will surface the error
    }
  }

  /** True when every cased letter in the fact is ASCII (a-z, A-Z). */
  private static boolean allCasedCharsAscii(String fact) {
    for (int i = 0; i < fact.length(); i++) {
      char c = fact.charAt(i);
      if (Character.isLetter(c) && !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Applies the R1 rejection prefilter to every compiled matcher, regardless of engine strategy
   * (DFA, NFA, PikeVM, BitState, hybrid, recursive descent, ...). Wrapping is a pure input
   * rejection: it can only return no-match earlier, never a different match. A JDK fallback is
   * returned unwrapped: the literal comes from reggie's own parse, which may read a construct
   * differently from the JDK.
   */
  private static ReggieMatcher wrapCompiled(ReggieMatcher matcher, String pattern) {
    if (matcher == null || matcher.isJdkFallback()) {
      return matcher;
    }
    PrefilterFact fact =
        LITERAL_CACHE.computeIfAbsent(pattern, RuntimeCompiler::computeRequiredLiteral);
    if (fact == null || fact.literal().isEmpty()) {
      return matcher;
    }
    return PrefilteringMatcher.wrap(matcher, fact.literal(), fact.asciiCaseInsensitive());
  }

  private static ReggieMatcher reportPattern(ReggieMatcher matcher, String pattern) {
    matcher.setReportedPattern(pattern);
    return matcher;
  }

  private static final char NAME_SEP = ''; // US (unit separator)
  private static final char PAIR_SEP = ''; // RS (record separator)

  /** Encodes a group-name-to-index map into a compact string for baking into a delegating stub. */
  public static String encodeNameMap(Map<String, Integer> nameMap) {
    if (nameMap == null || nameMap.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<String, Integer> e : nameMap.entrySet()) {
      if (sb.length() > 0) {
        sb.append(PAIR_SEP);
      }
      sb.append(e.getKey()).append(NAME_SEP).append(e.getValue());
    }
    return sb.toString();
  }

  /** Inverse of {@link #encodeNameMap}. Returns an empty map for an empty string. */
  public static Map<String, Integer> decodeNameMap(String encoded) {
    if (encoded == null || encoded.isEmpty()) {
      return java.util.Collections.emptyMap();
    }
    Map<String, Integer> m = new java.util.LinkedHashMap<>();
    int i = 0;
    while (i < encoded.length()) {
      int pairEnd = encoded.indexOf(PAIR_SEP, i);
      if (pairEnd < 0) {
        pairEnd = encoded.length();
      }
      int sep = encoded.indexOf(NAME_SEP, i);
      String name = encoded.substring(i, sep);
      int idx = Integer.parseInt(encoded.substring(sep + 1, pairEnd));
      m.put(name, idx);
      i = pairEnd + 1;
    }
    return m;
  }

  /**
   * Compile a pattern that the annotation processor resolved to {@code PIKEVM_CAPTURE}, skipping
   * strategy re-analysis. The NFA is still built by the canonical runtime builder; only the routing
   * decision and name map are carried from compile time. Used by generated delegating stubs.
   */
  /**
   * Constructs the PikeVM fallback matcher used by DETERMINISTIC_CHAIN_BYTECODE generated classes
   * on find-budget overflow (doc/2026-09-01-deterministic-chain-bytecode-design.md §4). Public and
   * static because the generated classes live in any package (the annotation-processor path emits
   * them into the user's package). The construction happens lazily at first overflow —
   * parse-at-overflow keeps the generated class constructor signature pattern-only, so the runtime
   * and annotation-processor generators emit byte-identical classes.
   *
   * <p>The lazy-aware NFA builder is required: chain-family patterns with lazy quantifiers keep
   * their priority semantics only through {@code ThompsonBuilder(true)}.
   *
   * <p>The generated chain matcher is shared across threads, but a {@link PikeVMMatcher} writes
   * per-call buffers, so the result is a {@link PooledMatcher} over PikeVM instances that share one
   * NFA and {@link PikeVMMatcher.DfaBundle}.
   *
   * @param pattern the pattern this matcher was generated for
   * @param nameToIndex the named-group map of the generated instance (for group(name) on fallback
   *     results); may be empty
   */
  public static ReggieMatcher createChainFallback(
      String pattern, Map<String, Integer> nameToIndex) {
    try {
      RegexParser parser = new RegexParser();
      RegexNode ast = parser.parse(pattern);
      NFA nfa = new ThompsonBuilder(true).build(ast, GroupCounter.count(pattern));
      return new PooledMatcher(
          MethodHandles.insertArguments(
              CHAIN_FALLBACK_INSTANCE,
              0,
              nfa,
              pattern,
              new PikeVMMatcher.DfaBundle(nfa),
              nameToIndex == null ? Collections.emptyMap() : nameToIndex));
    } catch (RegexParser.ParseException e) {
      throw new java.util.regex.PatternSyntaxException(e.getMessage(), pattern, -1);
    }
  }

  private static final MethodHandle CHAIN_FALLBACK_INSTANCE;

  static {
    try {
      CHAIN_FALLBACK_INSTANCE =
          MethodHandles.lookup()
              .findStatic(
                  RuntimeCompiler.class,
                  "chainFallbackInstance",
                  MethodType.methodType(
                      ReggieMatcher.class,
                      NFA.class,
                      String.class,
                      PikeVMMatcher.DfaBundle.class,
                      Map.class));
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static ReggieMatcher chainFallbackInstance(
      NFA nfa, String pattern, PikeVMMatcher.DfaBundle bundle, Map<String, Integer> nameToIndex) {
    PikeVMMatcher m = new PikeVMMatcher(nfa, pattern, bundle);
    m.setNameToIndex(nameToIndex);
    return m;
  }

  public static ReggieMatcher compilePikeVm(String pattern, String encodedNames) {
    PikeVMEntry entry = STUB_PIKEVM_CACHE.get(pattern);
    if (entry != null) {
      return entry.newMatcher(pattern);
    }
    try {
      RegexParser parser = new RegexParser();
      RegexNode ast = parser.parse(pattern);
      String pikeVmFallbackReason =
          FallbackPatternDetector.needsFallback(
              ast, PatternAnalyzer.MatchingStrategy.PIKEVM_CAPTURE);
      if (pikeVmFallbackReason != null) {
        throw new UnsupportedPatternException(
            "PIKEVM_CAPTURE pattern is unsafe: " + pikeVmFallbackReason + " in /" + pattern + "/");
      }
      Map<String, Integer> nameMap = decodeNameMap(encodedNames);
      int groupCount = GroupCounter.count(pattern);
      // lazyAware: lazy quantifiers must compile with lazy (shortest-first) priority, or the
      // extracted capture spans take the greedy split and diverge from the JDK (group spans of
      // both match() and findMatch*()). Every other PikeVM compile site builds lazy-aware.
      NFA nfa = new ThompsonBuilder(true).build(ast, groupCount);
      STUB_PIKEVM_CACHE.putIfAbsent(pattern, new PikeVMEntry(nfa, nameMap));
      return STUB_PIKEVM_CACHE.get(pattern).newMatcher(pattern);
    } catch (RegexParser.ParseException e) {
      throw new java.util.regex.PatternSyntaxException(e.getMessage(), pattern, -1);
    }
  }

  /**
   * Entry point of annotation-processor stubs for patterns that run on {@link
   * BackrefBacktrackMatcher}. The processor admits only patterns {@link
   * BacktrackSupport#unsupportedFeature} accepts; the check is repeated here for stubs compiled
   * against a different codegen version.
   */
  public static ReggieMatcher compileBackrefBacktrack(String pattern, String encodedNames) {
    BacktrackEntry entry = STUB_BACKTRACK_NFA_CACHE.get(pattern);
    if (entry != null) {
      return entry.newMatcher(pattern);
    }
    try {
      RegexNode ast = new RegexParser().parse(pattern);
      if (PatternAnalyzer.hasGrapheme(ast)
          && !GraphemeData.supported(
              Runtime.version().feature(), Runtime.version().pre().isPresent())) {
        throw new UnsupportedPatternException(
            "native grapheme matching requires a supported GA JDK 21-27 profile; running "
                + Runtime.version());
      }
      NFA nfa;
      try {
        nfa = new ThompsonBuilder(true, true).build(ast, GroupCounter.count(pattern));
      } catch (UnsupportedOperationException e) {
        throw new UnsupportedPatternException(
            "backtracking engine cannot build /" + pattern + "/: " + e.getMessage());
      }
      String unsupported = BacktrackSupport.unsupportedFeature(nfa);
      if (unsupported != null) {
        throw new UnsupportedPatternException(
            "backtracking engine does not execute " + unsupported + " in /" + pattern + "/");
      }
      STUB_BACKTRACK_NFA_CACHE.putIfAbsent(
          pattern, new BacktrackEntry(nfa, decodeNameMap(encodedNames)));
      return STUB_BACKTRACK_NFA_CACHE.get(pattern).newMatcher(pattern);
    } catch (RegexParser.ParseException e) {
      throw new PatternSyntaxException(e.getMessage(), pattern, -1);
    }
  }

  /**
   * Test hook: compiles a RECURSIVE_DESCENT pattern with the recursive-descent generator's
   * choice-point code (not one-way), which {@link #compile} does not use (step 5.5 refuses such
   * patterns). Uncached.
   *
   * @throws IllegalArgumentException when the analyzer does not select RECURSIVE_DESCENT
   */
  static ReggieMatcher compileRecursiveDescentForTest(String pattern) throws Exception {
    RegexParser parser = new RegexParser();
    RegexNode ast = parser.parse(pattern);
    NFA nfa =
        PatternAnalyzer.requiresRecursiveDescent(ast)
            ? null
            : new ThompsonBuilder().build(ast, GroupCounter.count(pattern));
    PatternAnalyzer.MatchingStrategyResult result =
        new PatternAnalyzer(ast, nfa).analyzeAndRecommend();
    if (result.strategy != PatternAnalyzer.MatchingStrategy.RECURSIVE_DESCENT) {
      throw new IllegalArgumentException(pattern + " -> " + result.strategy);
    }
    byte[] bytecode =
        generateBytecode(pattern, result, nfa, ast, isCaseInsensitive(pattern), false);
    Class<? extends ReggieMatcher> matcherClass =
        LOOKUP
            .defineHiddenClass(bytecode, true, MethodHandles.Lookup.ClassOption.NESTMATE)
            .lookupClass()
            .asSubclass(ReggieMatcher.class);
    ReggieMatcher matcher = instantiateFromClass(matcherClass, pattern);
    if (!parser.getGroupNameMap().isEmpty()) {
      matcher.setNameToIndex(parser.getGroupNameMap());
    }
    return matcher;
  }

  /**
   * Compile with explicit cache key (for user-controlled caching).
   *
   * @param key custom cache key
   * @param pattern the regex pattern string
   * @return compiled matcher
   * @throws PatternSyntaxException if pattern is invalid
   */
  public static ReggieMatcher cached(String key, String pattern) {
    return cached(key, pattern, ReggieOptions.DEFAULT);
  }

  /**
   * Compile with explicit cache key and runtime compilation options. User keys live in their own
   * namespace, separate from the {@link #compile(String, ReggieOptions)} cache. Repeated calls with
   * the same key, pattern and options return the same instance; a matcher whose strategy writes
   * instance state while matching is returned as a {@link PooledMatcher}, so the shared instance is
   * thread-safe.
   *
   * @throws IllegalStateException if the key is already mapped to a different pattern or to the
   *     same pattern with different options
   */
  public static ReggieMatcher cached(String key, String pattern, ReggieOptions options) {
    CompilationKey engineKey = cacheKeyFor(pattern, options);
    UserEntry entry = USER_CACHE.get(key);
    if (entry == null) {
      entry =
          USER_CACHE.computeIfAbsent(
              key,
              k ->
                  new UserEntry(pattern, engineKey, compileUserEntry(pattern, options, engineKey)));
    }
    if (!entry.engineKey().equals(engineKey)) {
      throw new IllegalStateException(
          "Cache key '"
              + key
              + (entry.pattern().equals(pattern)
                  ? "' is already mapped to the same pattern with different options"
                  : "' is already mapped to a different pattern"));
    }
    return entry.matcher();
  }

  private static final MethodHandle COMPILE_WITH_OPTIONS;

  static {
    try {
      COMPILE_WITH_OPTIONS =
          MethodHandles.lookup()
              .findStatic(
                  RuntimeCompiler.class,
                  "compile",
                  MethodType.methodType(ReggieMatcher.class, String.class, ReggieOptions.class));
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  /**
   * Builds the matcher for a {@code cached()} entry under the total compile deadline, without
   * publishing it to {@code PATTERN_CACHE}. A mutable-strategy matcher is wrapped in a {@link
   * PooledMatcher} whose factory is {@link #compile(String, ReggieOptions)}, which returns a fresh
   * matcher for {@code engineKey} from the fast path.
   */
  private static ReggieMatcher compileUserEntry(
      String pattern, ReggieOptions options, CompilationKey engineKey) {
    setTotalCompileDeadline();
    try {
      ReggieMatcher fresh = newMutableInstance(pattern, engineKey);
      if (fresh == null) {
        ReggieMatcher compiled =
            wrapCompiled(
                compileInternal(
                    pattern, options, engineKey, LinearTokenSequenceAdmission.forSource(pattern)),
                pattern);
        fresh = newMutableInstance(pattern, engineKey);
        if (fresh == null) {
          return compiled;
        }
      }
      return new PooledMatcher(
          MethodHandles.insertArguments(COMPILE_WITH_OPTIONS, 0, pattern, options), fresh);
    } finally {
      clearTotalCompileDeadline();
    }
  }

  /**
   * Clears all caches, including {@code cached()} user keys, runtime engine/factory entries,
   * annotation-stub entries, and {@code STRUCTURE_CACHE} (all hidden Class objects). Clearing the
   * structure cache releases hidden-class references, allowing the JVM to reclaim the metaspace
   * they occupy. For workloads compiling many unique user-provided patterns, call this periodically
   * to avoid unbounded metaspace growth.
   */
  public static void clearCache() {
    PATTERN_CACHE.clear();
    USER_CACHE.clear();
    NFA_CLASS_CACHE.clear();
    PIKEVM_NFA_CACHE.clear();
    STUB_PIKEVM_CACHE.clear();
    BITSTATE_NFA_CACHE.clear();
    OVER_JIT_SPLIT_CACHE.clear();
    STRUCTURE_CACHE.clear();
    BACKTRACK_NFA_CACHE.clear();
    STUB_BACKTRACK_NFA_CACHE.clear();
    HYBRID_CACHE.clear();
    LITERAL_CACHE.clear();
  }

  /** Get current pattern cache size (level 1), including {@code cached()} user keys. */
  public static int cacheSize() {
    return PATTERN_CACHE.size() + USER_CACHE.size();
  }

  /**
   * Get structural cache size (level 2). This represents the number of unique bytecode structures
   * generated.
   */
  public static int structuralCacheSize() {
    return STRUCTURE_CACHE.size();
  }

  /**
   * Get a diagnostic string snapshot of all level-1 cache keys. Default unflagged patterns and user
   * keys are returned verbatim. Flags and non-default options are rendered in a readable suffix.
   * This display is not an identity encoding, so distinct entries may collapse in the returned set.
   */
  public static Set<String> cachedPatterns() {
    return java.util.stream.Stream.concat(
            PATTERN_CACHE.keySet().stream().map(RuntimeCompiler::cacheKeyToDisplayString),
            USER_CACHE.keySet().stream())
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
  }

  private static String cacheKeyToDisplayString(CompilationKey key) {
    if (key.flags() == 0 && key.enabledOptions().isEmpty()) {
      return key.pattern();
    }
    String options =
        key.enabledOptions().stream()
            .map(ReggieOption::name)
            .collect(java.util.stream.Collectors.joining(","));
    if (key.flags() == 0) {
      return key.pattern() + " [options=" + options + "]";
    }
    String optionsSuffix = options.isEmpty() ? "" : " options=" + options;
    return key.pattern() + " [flags=" + key.flags() + optionsSuffix + "]";
  }

  private static CompilationKey cacheKeyFor(String pattern, ReggieOptions options) {
    return compilationKey(pattern, 0, options);
  }

  private static CompilationKey compilationKey(String pattern, int flags, ReggieOptions options) {
    List<ReggieOption> enabledOptions = new ArrayList<>();
    for (ReggieOption option : ReggieOption.values()) {
      if (options.has(option)) {
        enabledOptions.add(option);
      }
    }
    return new CompilationKey(pattern, flags, enabledOptions);
  }

  /**
   * Carries the source-level semantic profile used only to admit the named-capture LTS shortcut.
   *
   * <p>The normalized pattern cannot supply this information: explicit {@link ReggieFlags#DOTALL}
   * is encoded as a leading {@code (?s)}, while the same text may have been present in the caller's
   * original source.
   */
  private record LinearTokenSequenceAdmission(boolean isEligible, boolean isDotAll) {
    private static final String LEADING_DOTALL_MODIFIER = "(?s)";

    private static LinearTokenSequenceAdmission forSource(String source) {
      if (!hasSourceInlineModifier(source)) {
        return new LinearTokenSequenceAdmission(true, false);
      }
      // A leading "(?s)" with no OTHER inline modifier is equivalent to passing
      // ReggieFlags.DOTALL, so admit it the same way forFlags() would.
      if (source.startsWith(LEADING_DOTALL_MODIFIER)
          && !hasSourceInlineModifier(source.substring(LEADING_DOTALL_MODIFIER.length()))) {
        return new LinearTokenSequenceAdmission(true, true);
      }
      return new LinearTokenSequenceAdmission(false, false);
    }

    private static LinearTokenSequenceAdmission forFlags(String source, int flags) {
      boolean isDotAll = flags == ReggieFlags.DOTALL;
      boolean isEligible = (flags == 0 || isDotAll) && !hasSourceInlineModifier(source);
      return new LinearTokenSequenceAdmission(isEligible, isDotAll);
    }
  }

  /**
   * Intentionally re-implements a minimal lexical scan ({@code \Q...\E} and {@code (?#...)}-comment
   * awareness, with class boundaries from {@link PatternLexer#skipClass}) independently of {@link
   * RegexParser}'s tokenizer, purely to gate native-route admission. Any future change to how
   * {@link RegexParser} recognizes character classes, quoting, or comment groups must be mirrored
   * here, or admission can silently diverge from the real parser.
   */
  static boolean hasSourceInlineModifier(String source) {
    int index = 0;
    while (index < source.length()) {
      char ch = source.charAt(index);
      if (ch == '\\') {
        if (index + 1 < source.length() && source.charAt(index + 1) == 'Q') {
          index += 2;
          while (index < source.length()) {
            if (source.charAt(index) == '\\'
                && index + 1 < source.length()
                && source.charAt(index + 1) == 'E') {
              index += 2;
              break;
            }
            index++;
          }
        } else {
          index += 2;
        }
        continue;
      }
      if (ch == '[') {
        // Comment mode is taken as off: the scan stops at the first inline modifier.
        index = PatternLexer.skipClass(source, index, false);
        continue;
      }
      if (ch == '(' && index + 1 < source.length() && source.charAt(index + 1) == '?') {
        int modifierStart = index + 2;
        if (modifierStart < source.length() && source.charAt(modifierStart) == '#') {
          index = modifierStart + 1;
          while (index < source.length() && source.charAt(index) != ')') {
            index++;
          }
          if (index < source.length()) {
            index++;
          }
          continue;
        }
        int cursor = modifierStart;
        while (cursor < source.length() && isInlineModifierCharacter(source.charAt(cursor))) {
          cursor++;
        }
        if (cursor > modifierStart
            && cursor < source.length()
            && (source.charAt(cursor) == ':' || source.charAt(cursor) == ')')) {
          return true;
        }
      }
      index++;
    }
    return false;
  }

  private static boolean isInlineModifierCharacter(char ch) {
    return ch == 'i' || ch == 'm' || ch == 's' || ch == 'x' || ch == '-';
  }

  private static CompilationKey cacheKeyForFlags(String pattern, int flags, ReggieOptions options) {
    return compilationKey(pattern, flags, options);
  }

  /**
   * Total wall-clock budget for a single compile (all phases: parse, NFA build, analysis/
   * determinization passes, code generation), in milliseconds; 0 disables. The per- determinization
   * deadline (-Dreggie.dfa.deadlineMs) bounds each analysis pass; this bounds the WHOLE compile, so
   * a pattern that needs several failing passes (e.g. the nested (a|b){0,256}x12 unrolling tries
   * multiple DFA routes before PikeVM) cannot spend passes x deadline. The deadline is clamped into
   * every determinization (see SubsetConstructor.TOTAL_COMPILE_DEADLINE_NANOS), so a tight total
   * actually binds. On expiry the compile falls back to java.util.regex (or throws
   * UnsupportedPatternException without ALLOW_JDK_FALLBACK).
   */
  static final String TOTAL_COMPILE_DEADLINE_PROPERTY = "reggie.compile.totalDeadlineMs";

  static final long TOTAL_COMPILE_DEADLINE_DEFAULT_MS = 10_000L;

  /**
   * Read per compile (not cached at class init) so tests and embedders can adjust the knob without
   * restarting the JVM. 0 disables.
   */
  private static long totalCompileDeadlineMs() {
    return Long.getLong(TOTAL_COMPILE_DEADLINE_PROPERTY, TOTAL_COMPILE_DEADLINE_DEFAULT_MS);
  }

  /** Sets the compile-scope deadline ThreadLocal for this thread; returns the absolute nanos. */
  private static long setTotalCompileDeadline() {
    long ms = totalCompileDeadlineMs();
    long deadline = ms > 0 ? System.nanoTime() + ms * 1_000_000L : 0L;
    if (deadline > 0) {
      com.datadoghq.reggie.codegen.automaton.SubsetConstructor.TOTAL_COMPILE_DEADLINE_NANOS.set(
          deadline);
    }
    return deadline;
  }

  private static void clearTotalCompileDeadline() {
    com.datadoghq.reggie.codegen.automaton.SubsetConstructor.TOTAL_COMPILE_DEADLINE_NANOS.remove();
  }

  private static boolean totalDeadlineExceeded() {
    Long deadline =
        com.datadoghq.reggie.codegen.automaton.SubsetConstructor.TOTAL_COMPILE_DEADLINE_NANOS.get();
    return deadline != null && deadline > 0 && System.nanoTime() > deadline;
  }

  private static String totalDeadlineReason() {
    return "total compile deadline exceeded ("
        + totalCompileDeadlineMs()
        + " ms; raise -Dreggie.compile.totalDeadlineMs, set 0 to disable) — pattern is too"
        + " expensive to compile natively";
  }

  private static String normalizePatternFlags(String pattern, int flags) {
    if (!ReggieFlags.areSupported(flags)) {
      throw new IllegalArgumentException("Unsupported Reggie regex flags: " + flags);
    }

    StringBuilder normalized = new StringBuilder(pattern.length() + 12);
    // CASE_INSENSITIVE is emitted first so isCaseInsensitive() retains its existing routing hint.
    if ((flags & ReggieFlags.CASE_INSENSITIVE) != 0) {
      normalized.append("(?i)");
    }
    if ((flags & ReggieFlags.MULTILINE) != 0) {
      normalized.append("(?m)");
    }
    if ((flags & ReggieFlags.DOTALL) != 0) {
      normalized.append("(?s)");
    }
    if ((flags & ReggieFlags.UNICODE_CHARACTER_CLASS) != 0) {
      normalized.append("(?U)");
    }
    normalized.append(
        (flags & ReggieFlags.LITERAL) != 0 ? java.util.regex.Pattern.quote(pattern) : pattern);
    return normalized.toString();
  }

  private static ReggieMatcher fallbackOrThrow(
      String pattern, String reason, Map<String, Integer> nameMap, ReggieOptions options) {
    if (!options.has(ReggieOption.ALLOW_JDK_FALLBACK)) {
      throw new UnsupportedPatternException(reason);
    }
    ReggieMatcher fallback;
    try {
      fallback = new JavaRegexFallbackMatcher(pattern, reason);
    } catch (PatternSyntaxException e) {
      // Recursive-descent syntax ((?|, (?(1), (?N)) the JDK cannot parse: no fallback exists
      throw new UnsupportedPatternException(reason, e);
    }
    noteRouting("JAVA_FALLBACK: " + reason);
    if (nameMap != null && !nameMap.isEmpty()) {
      fallback.setNameToIndex(nameMap);
    }
    return fallback;
  }

  // ---- routing introspection (debug tooling; see BytecodeDebugger) ----

  /**
   * HotSpot's HugeMethodLimit: methods whose bytecode exceeds this are not JIT-compiled and run
   * interpreted (measured 20.8x/17.8x penalty via -XX:-DontCompileHugeMethods on identical code —
   * see doc find-jit-hugemethodlimit). With ALLOW_JDK_FALLBACK, generated classes whose largest
   * method exceeds it are declined to a matcher from {@link #overJitNative} or, when that returns
   * {@code null}, to the JDK fallback (see the generation gate in compileInternal); one-way
   * recursive-descent classes go to the backtracker instead, and keep the generated (interpreted)
   * class when the backtracker cannot run them. When the JDK cannot parse the pattern either, a
   * structure-cache miss keeps the generated (interpreted) class, but a verified structure-cache
   * hit throws {@link UnsupportedPatternException}. The strict-compile contract is unchanged:
   * without ALLOW_JDK_FALLBACK the generated (interpreted but correct) matcher is still returned.
   */
  static final int JIT_HUGE_METHOD_LIMIT = 8000;

  /** JDK-fallback reason for a generated method over {@link #JIT_HUGE_METHOD_LIMIT}. */
  private static final String OVER_JIT_LIMIT_REASON =
      "generated method exceeds HotSpot's JIT method-size limit ("
          + JIT_HUGE_METHOD_LIMIT
          + " bytecodes) — interpreted execution would be slower than the JDK";

  /**
   * Largest single-method bytecode length in a generated class, by direct classfile walk (magic,
   * constant pool, fields, then each method's Code attribute's u4 code_length). Returns -1 on any
   * parse anomaly, which callers treat as "no gate" (the matcher is returned as before).
   */
  static int largestMethodBytecodes(byte[] classBytes) {
    try {
      java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(classBytes);
      b.getInt(); // magic
      b.getShort();
      b.getShort(); // minor, major
      int cpCount = Short.toUnsignedInt(b.getShort());
      String[] utf8 = new String[cpCount];
      for (int idx = 1; idx < cpCount; ) {
        int tag = b.get() & 0xFF;
        switch (tag) {
          case 1: // CONSTANT_Utf8
            {
              int len = Short.toUnsignedInt(b.getShort());
              byte[] s = new byte[len];
              b.get(s);
              utf8[idx] = new String(s, java.nio.charset.StandardCharsets.UTF_8);
              break;
            }
          case 3:
          case 4: // Integer, Float: u4 payload
            b.getInt();
            break;
          case 5:
          case 6: // Long, Double: 8-byte payload, two constant-pool slots
            b.getLong();
            idx++;
            break;
          case 7: // Class
          case 8: // String
          case 16: // MethodType
          case 19: // Module
          case 20: // Package
            b.getShort();
            break;
          case 9:
          case 10:
          case 11: // Fieldref, Methodref, InterfaceMethodref
          case 12: // NameAndType
          case 17: // Dynamic
          case 18: // InvokeDynamic
            b.getShort();
            b.getShort();
            break;
          case 15: // MethodHandle
            b.get();
            b.getShort();
            break;
          default:
            return -1; // unknown tag: no gate
        }
        idx++;
      }
      b.getShort(); // access_flags
      b.getShort(); // this_class
      b.getShort(); // super_class
      int interfaces = Short.toUnsignedInt(b.getShort());
      for (int k = 0; k < interfaces; k++) b.getShort();
      skipClassfileMembers(b); // fields
      int methods = Short.toUnsignedInt(b.getShort());
      int max = 0;
      for (int m = 0; m < methods; m++) {
        b.getShort(); // access_flags
        b.getShort(); // name_index
        b.getShort(); // descriptor_index
        int attrs = Short.toUnsignedInt(b.getShort());
        for (int at = 0; at < attrs; at++) {
          int nameIdx = Short.toUnsignedInt(b.getShort());
          int len = b.getInt();
          int attrStart = b.position();
          if ("Code".equals(nameIdx < cpCount ? utf8[nameIdx] : null)) {
            b.getShort(); // max_stack
            b.getShort(); // max_locals
            int codeLen = b.getInt();
            if (codeLen > max) max = codeLen;
          }
          b.position(attrStart + len);
        }
      }
      return max;
    } catch (Exception e) {
      return -1;
    }
  }

  /** Skips a fields/methods member table (u2 count + entries with attribute tables). */
  private static void skipClassfileMembers(java.nio.ByteBuffer b) {
    int count = Short.toUnsignedInt(b.getShort());
    for (int f = 0; f < count; f++) {
      b.getShort(); // access_flags
      b.getShort(); // name_index
      b.getShort(); // descriptor_index
      int attrs = Short.toUnsignedInt(b.getShort());
      for (int at = 0; at < attrs; at++) {
        b.getShort(); // attribute_name_index
        int len = b.getInt();
        b.position(b.position() + len);
      }
    }
  }

  /**
   * Last routing decision made by this thread's compile pipeline: set at every decision point
   * (fallback, hybrid, PikeVM, BitState, counted-loop, linear-token-sequence, generated bytecode)
   * so tooling can report the ACTUAL routing rather than an isolated re-analysis, which diverges
   * from the real pipeline (guards, admissions, caches).
   */
  static final ThreadLocal<String> ROUTING_NOTE = new ThreadLocal<>();

  /** Debug API (BytecodeDebugger, tests): result of a fresh full-pipeline compile. */
  public static final class RoutingInfo {
    public final String routing; // strategy/decision note from the pipeline
    public final String engineChain; // matcher class chain, wrapper -> engine
    public final ReggieMatcher matcher;

    RoutingInfo(String routing, String engineChain, ReggieMatcher matcher) {
      this.routing = routing;
      this.engineChain = engineChain;
      this.matcher = matcher;
    }
  }

  /**
   * Runs the real compile pipeline for {@code pattern} on a cleared cache and reports the actual
   * routing decision, the engine class chain, and the compiled matcher. Debug tooling API: it
   * CLEARS ALL COMPILATION CACHES first (fresh-compile behavior) and compiles with {@code
   * allowJdkFallback} so the routing note carries the fallback reason instead of throwing.
   */
  public static RoutingInfo describeRouting(String pattern) {
    clearCache();
    ROUTING_NOTE.remove();
    ReggieMatcher m = compile(pattern, ReggieOptions.builder().allowJdkFallback().build());
    String note = ROUTING_NOTE.get();
    if (note == null) {
      note = "unknown (pipeline did not record a decision)";
    }
    return new RoutingInfo(note, engineChainOf(m), m);
  }

  /**
   * Native matcher replacing a generated method over the JIT size limit, or {@code null} when
   * {@code candidate} is false, the pattern is not BitState-eligible, or {@link
   * FallbackPatternDetector} refuses BitState for it. Otherwise, with the lazy-aware Thompson NFA
   * of {@code ast}:
   *
   * <ol>
   *   <li>When {@code options} allow JDK fallback, {@code options} do not request {@link
   *       ReggieOption#CAPTURE_NAMED_ONLY}, {@link #mayEnableCaseInsensitive} is false for {@code
   *       pattern}, {@link LaurikariEligibility} accepts the NFA, and the JDK can parse {@code
   *       pattern}: an {@link OverJitSplitMatcher} that runs the find family on a {@link
   *       LaurikariDfaMatcher} over the NFA and the whole-input family on a {@link
   *       JavaRegexFallbackMatcher} (the find family moves to the JDK half too once the Laurikari
   *       DFA cache is full; see {@link OverJitSplitMatcher}). Only this step builds a JDK half, so
   *       only this step requires JDK fallback. Case-insensitive patterns are excluded because
   *       {@link JavaRegexFallbackMatcher} compiles with {@code UNICODE_CASE}, which adds case
   *       folds (for example U+212A to k, U+017F to s) that the parser's case folding does not; the
   *       two halves would then disagree on such input. Named-only compilations ({@link
   *       ReggieOption#CAPTURE_NAMED_ONLY}) are excluded because {@code ast} has already had
   *       unnamed captures projected away while {@link JavaRegexFallbackMatcher} compiles the
   *       unprojected {@code pattern}; the two halves would then report different group sets.
   *   <li>Otherwise: a BitState matcher over the NFA.
   * </ol>
   */
  private static ReggieMatcher overJitNative(
      boolean candidate,
      PatternAnalyzer analyzer,
      RegexNode ast,
      int groupCount,
      boolean usePosixLastMatch,
      CompilationKey cacheKey,
      Map<String, Integer> nameMap,
      String pattern,
      ReggieOptions options) {
    if (!candidate
        || !analyzer.isBitStateEligible()
        || FallbackPatternDetector.needsFallback(
                ast, PatternAnalyzer.MatchingStrategy.BITSTATE_CAPTURE)
            != null) {
      return null;
    }
    NFA nativeNfa = new ThompsonBuilder(true).build(ast, groupCount);
    if (options.has(ReggieOption.ALLOW_JDK_FALLBACK)
        && !options.has(ReggieOption.CAPTURE_NAMED_ONLY)
        && !mayEnableCaseInsensitive(pattern)
        && LaurikariEligibility.isEligible(nativeNfa, usePosixLastMatch)) {
      // Search calls start on the Laurikari half, so the JDK half is built without the fallback
      // warning
      OverJitSplitEntry entry =
          OVER_JIT_SPLIT_CACHE.computeIfAbsent(
              cacheKey,
              k -> {
                try {
                  return new OverJitSplitEntry(
                      nativeNfa, groupCount, nameMap, new JavaRegexFallbackMatcher(pattern));
                } catch (PatternSyntaxException e) {
                  return null; // No JDK half: use BitState below
                }
              });
      if (entry != null) {
        noteRouting("LAURIKARI find / JDK matches (over JIT limit)");
        return entry.newMatcher(pattern);
      }
    }
    BITSTATE_NFA_CACHE.putIfAbsent(
        cacheKey, new BitStateEntry(nativeNfa, nameMap, usePosixLastMatch));
    noteRouting("BITSTATE_CAPTURE (generated method over the JIT size limit)");
    return BITSTATE_NFA_CACHE.get(cacheKey).newMatcher(pattern);
  }

  /**
   * True when {@code pattern} contains {@code (?} followed by a run of letters and {@code -} that
   * includes {@code i}. Every way to enable case-insensitive matching produces such a run: inline
   * {@code (?i)}, scoped {@code (?i:...)}, and {@link ReggieFlags#CASE_INSENSITIVE}, which {@link
   * #normalizePatternFlags} turns into a {@code (?i)} prefix. The check is conservative: it is also
   * true for {@code (?-i)} and for such text inside an escape, a character class or a {@code
   * \Q...\E} quote.
   */
  private static boolean mayEnableCaseInsensitive(String pattern) {
    int len = pattern.length();
    for (int i = pattern.indexOf("(?"); i >= 0; i = pattern.indexOf("(?", i + 2)) {
      for (int k = i + 2; k < len; k++) {
        char c = pattern.charAt(k);
        if (c == 'i') {
          return true;
        }
        if (c != '-' && !Character.isLetter(c)) {
          break;
        }
      }
    }
    return false;
  }

  /** Unwraps PrefilteringMatcher/NameEnrichingMatcher layers to describe the engine chain. */
  private static String engineChainOf(ReggieMatcher m) {
    StringBuilder sb = new StringBuilder(m.getClass().getSimpleName());
    java.lang.reflect.Field delegate;
    try {
      while (true) {
        java.lang.reflect.Field f = m.getClass().getDeclaredField("delegate");
        f.setAccessible(true);
        m = (ReggieMatcher) f.get(m);
        sb.append(" -> ").append(m.getClass().getSimpleName());
      }
    } catch (NoSuchFieldException done) {
      // leaf engine reached
    } catch (ReflectiveOperationException e) {
      sb.append(" -> (unwrap failed: ").append(e).append(')');
    }
    return sb.toString();
  }

  static void noteRouting(String note) {
    ROUTING_NOTE.set(note);
  }

  /**
   * Compile a pattern with an explicit L1 cache key. When the strategy is NFA-backed, the compiled
   * class is stored in NFA_CLASS_CACHE under {@code cacheKey} so that compile() can skip L1 and
   * return a fresh instance on every subsequent call.
   */
  private static ReggieMatcher compileInternal(
      String pattern,
      ReggieOptions options,
      CompilationKey cacheKey,
      LinearTokenSequenceAdmission linearTokenSequenceAdmission) {
    try {
      if (cacheKey.pattern().equals("\\X") && (cacheKey.flags() & ReggieFlags.LITERAL) == 0) {
        if (!GraphemeData.supported(
            Runtime.version().feature(), Runtime.version().pre().isPresent())) {
          return fallbackOrThrow(
              pattern,
              "native grapheme matching requires a supported GA JDK 21-27 profile; running "
                  + Runtime.version(),
              null,
              options);
        }
        noteRouting("GRAPHEME");
        return new GraphemeMatcher(pattern);
      }
      // 1. Parse pattern to AST
      RegexParser parser = new RegexParser();
      RegexNode ast = parser.parse(pattern);
      Map<String, Integer> nameMap = parser.getGroupNameMap();
      if (PatternAnalyzer.hasGrapheme(ast)
          && !GraphemeData.supported(
              Runtime.version().feature(), Runtime.version().pre().isPresent())) {
        return fallbackOrThrow(
            pattern,
            "native grapheme matching requires a supported GA JDK 21-27 profile; running "
                + Runtime.version(),
            nameMap,
            options);
      }
      if (totalDeadlineExceeded()) {
        return fallbackOrThrow(pattern, totalDeadlineReason(), nameMap, options);
      }
      if (options.has(ReggieOption.CAPTURE_NAMED_ONLY)) {
        ast = CaptureProjection.preserveNamedAndSemanticCaptures(ast);
        ReggieMatcher linearTokenSequenceMatcher =
            tryCompileLinearTokenSequence(pattern, ast, nameMap, linearTokenSequenceAdmission);
        if (linearTokenSequenceMatcher != null) {
          noteRouting("LINEAR_TOKEN_SEQUENCE (named-only admission)");
          return linearTokenSequenceMatcher;
        }
      }

      // 2. Check if pattern requires recursive descent (context-free features)
      // Do this early to avoid unnecessary NFA building
      int groupCount = GroupCounter.count(pattern);
      boolean caseInsensitive = isCaseInsensitive(pattern);
      NFA nfa;
      if (PatternAnalyzer.requiresRecursiveDescent(ast)) {
        // Pattern uses context-free features (subroutines, conditionals, etc.)
        // Skip NFA building - not needed for recursive descent strategy
        nfa = null;
      } else {
        // Build NFA for regular patterns
        ThompsonBuilder nfaBuilder = new ThompsonBuilder();
        nfa = nfaBuilder.build(ast, groupCount);
      }

      // 2.5. Counted-loop lowering: bounded quantifiers whose
      // unrolled tail exceeded the builder's budget were lowered to counted-loop markers (one
      // body copy + counter instead of monster unrolling). Only the counter-aware backtracking
      // matcher can execute them — every other engine, and the analysis passes below, would
      // misread the loops as unbounded (x* instead of x{min,max}) — so skip analysis entirely.
      // Rebuild the NFA lazy-aware so lazy quantifiers get correct marker priority (the main
      // build above is not lazy-aware; the rebuild costs ~ms, which is the whole point of the
      // lowering: the semver {0,256} family drops from 2.3s/567k states to ~100ms/~2.6k states).
      if (nfa != null && nfa.hasCountedLoops()) {
        String unsupported = countedLoopUnsupportedFeature(nfa);
        if (unsupported != null) {
          // The counter-aware matcher executes only plain NFA semantics (consuming states, group
          // boundaries, backrefs, anchors). A pattern that ALSO needs lookaround assertions,
          // conditionals or atomic groups would have those states misread as plain epsilon —
          // e.g. (?=b)a{0,6000} matches "a" when the JDK rejects it. Such patterns cannot run on
          // the lowered NFA; the unrolled form is the monster the lowering exists to bound.
          return fallbackOrThrow(
              pattern,
              "bounded quantifier over the lowering budget combined with "
                  + unsupported
                  + " — the counted-loop engine does not execute it",
              nameMap,
              options);
        }
        NFA countedNfa = new ThompsonBuilder(true).build(ast, groupCount);
        BACKTRACK_NFA_CACHE.putIfAbsent(cacheKey, new BacktrackEntry(countedNfa, nameMap));
        noteRouting("COUNTED_LOOP_BACKTRACK (lowered bounded quantifiers)");
        return BACKTRACK_NFA_CACHE.get(cacheKey).newMatcher(pattern);
      }

      // 3. Analyze and select strategy
      PatternAnalyzer analyzer = new PatternAnalyzer(ast, nfa);
      PatternAnalyzer.MatchingStrategyResult result = analyzer.analyzeAndRecommend();
      if (totalDeadlineExceeded() && !isNfaBacked(result.strategy)) {
        // Deadline expired mid-analysis. If the analysis already selected an NFA-backed
        // strategy (PikeVM/BitState/OptimizedNFA), finish it anyway: the remaining work is a
        // cheap linear NFA build, and such patterns (e.g. nested (a|b){0,256}x12 unrollings)
        // are exactly the shapes java.util.regex CANNOT match in bounded time — falling back
        // would move the denial of service from compile time to match time. Only patterns
        // that still face expensive code generation fall back.
        return fallbackOrThrow(pattern, totalDeadlineReason(), nameMap, options);
      }

      // 3.5. Fall back to java.util.regex for DFA anchor-condition dilution not covered by
      // explicit misplaced-anchor or string-end-anchor checks: OPTIMIZED_NFA may produce wrong
      // results for these patterns (e.g. dot matching newline, group-span bugs).
      // PIKEVM_CAPTURE evaluates anchors correctly at every search position; anchorConditionDiluted
      // on a PIKEVM result is only used by the hybrid pre-check (§4 below) to skip the DFA pass.
      // BITSTATE_CAPTURE shares this guard: it is an NFA interpreter with identical anchor
      // semantics to PIKEVM_CAPTURE (same NFA, same checkAnchor logic), just a different traversal
      // strategy over it.
      if (result.anchorConditionDiluted
          && result.strategy != PatternAnalyzer.MatchingStrategy.PIKEVM_CAPTURE
          && result.strategy != PatternAnalyzer.MatchingStrategy.BITSTATE_CAPTURE) {
        return fallbackOrThrow(
            pattern, "anchor condition diluted in DFA construction", nameMap, options);
      }
      if (result.alternationPriorityConflict) {
        // Re-route to PikeVM instead of refusing: the conflict only means the DFA (longest-match)
        // cannot express Java's first-alternative preference, which PikeVM expresses by
        // construction and still runs in linear time (find-refusal-set-parity: tableName /
        // requirements.txt / semver pre-post-dev rules measured 0 JDK-oracle findings on PikeVM).
        // FallbackPatternDetector stays the safety net: shapes where PikeVM itself diverges
        // (nullable-nullable captures, anchors in quantifiers) keep the original refusal.
        if (nfa != null
            && FallbackPatternDetector.needsFallback(
                    ast, PatternAnalyzer.MatchingStrategy.PIKEVM_CAPTURE)
                == null) {
          NFA pikeVmNfa = new ThompsonBuilder(true).build(ast, groupCount);
          PIKEVM_NFA_CACHE.putIfAbsent(cacheKey, new PikeVMEntry(pikeVmNfa, nameMap));
          noteRouting("PIKEVM_CAPTURE (alternation-priority conflict re-route from DFA strategy)");
          return PIKEVM_NFA_CACHE.get(cacheKey).newMatcher(pattern);
        }
        return fallbackOrThrow(
            pattern,
            "alternation priority conflict: DFA longest-match vs NFA first-alternative",
            nameMap,
            options);
      }
      // A6 [NEEDS-RND]: captureAmbiguous=true means the NFA has a bypass path around at least one
      // capturing group (reachable accept state without entering that group's enterGroup marker).
      // Native backref strategies cannot resolve which thread's binding wins in that case.
      // Fix requires per-state group arrays (issue #38 Cat B). See BackrefEngineGapsTest.a6.
      if (result.captureAmbiguous) {
        return fallbackOrThrow(
            pattern,
            "capture-ambiguous group bindings: group spans require java.util.regex semantics",
            nameMap,
            options);
      }

      // 4. needsFallback guard for ALL strategies. Patterns that need JDK fallback
      // (e.g. nullable group content with nullable outer quantifier, anchors in quantified
      // capturing groups) must not be wrapped in a hybrid matcher — the DFA boolean path can
      // produce incorrect results for these shapes. This runs BEFORE the hybrid check and
      // BEFORE the PIKEVM/BITSTATE early returns, so it also catches DFA_*_WITH_GROUPS
      // patterns that usePosixLastMatch routes into hybrid.
      // A pattern step 4.5 runs on the backtracker is checked as such.
      NFA backtrackNfa = null;
      String backtrackRefusal = null; // why the backtracker cannot run a RECURSIVE_DESCENT pattern
      boolean recursiveDescent =
          result.strategy == PatternAnalyzer.MatchingStrategy.RECURSIVE_DESCENT;
      boolean graphemeBacktrack =
          result.strategy == PatternAnalyzer.MatchingStrategy.GRAPHEME_BACKTRACK;
      // A one-way pattern (no choice point the generator would have to retry) stays on the
      // recursive-descent generator: it skips the backtracker (4.5) and the hybrid (5).
      boolean rdOneWay =
          recursiveDescent
              && RecursiveDescentChoiceAnalysis.isOneWay(ast)
              && FallbackPatternDetector.needsFallback(ast, result.strategy, false) == null;
      if (!rdOneWay
          && (nfa != null || recursiveDescent || graphemeBacktrack)
          && BacktrackSupport.routesToBacktracker(result.strategy, nfa)) {
        try {
          backtrackNfa = new ThompsonBuilder(true, true).build(ast, groupCount);
        } catch (UnsupportedOperationException e) {
          // RECURSIVE_DESCENT / GRAPHEME_BACKTRACK is refused when the backtracker NFA
          // cannot be built (the state cap, or a call to a missing group)
          if (!recursiveDescent && !graphemeBacktrack) {
            throw e;
          }
          backtrackRefusal = "the backtracking engine cannot build it: " + e.getMessage();
        }
        String unsupported =
            backtrackNfa == null ? null : BacktrackSupport.unsupportedFeature(backtrackNfa);
        if (unsupported != null) {
          backtrackNfa = null;
          backtrackRefusal = "the backtracking engine does not execute " + unsupported;
        }
      }
      String fallbackReason =
          FallbackPatternDetector.needsFallback(ast, result.strategy, backtrackNfa != null);
      if (fallbackReason != null) {
        return fallbackOrThrow(pattern, fallbackReason, nameMap, options);
      }

      // 4.5. Generic backreference patterns and lookaround patterns run on the priority-ordered
      // backtracker: the generated OPTIMIZED_NFA_WITH_BACKREFS find family keeps the longest
      // candidate end, not Java's leftmost-first match (\d*(\d+)x\1 on "11x11": JDK 0..4,
      // longest 0..5), and OPTIMIZED_NFA_WITH_LOOKAROUND loses alternation priority in group spans
      // ((?=a)(a|ab)(b*) on "ab": JDK g1=0..1, generated 0..2) and in the match end
      // ((?:a|ab)(?=b) on "abb": JDK 0..1, generated 0..2). HYBRID_DFA_LOOKAHEAD likewise
      // mis-spans groups (([^a]*)[^a](?=[ab]*) on "b": JDK g1=0..0, hybrid 0..1) and keeps the
      // longest match end ((?<=a|a).(?:(?:[ab]|[ab][^a])|[ab][ab](?=c+)) on "aaab": JDK 1..3,
      // hybrid 1..4). SPECIALIZED_MULTIPLE_LOOKAHEADS and SPECIALIZED_LITERAL_LOOKAHEADS share the
      // generated NFA and its longest end ((?=.*a)(?=.*b)(?:x|xy) on "xy ab": JDK 0..1, generated
      // 0..2). The RECURSIVE_DESCENT generator commits to the first successful choice of most
      // choice points ((a|ab)\1+c on "ababc": JDK matches at 0, the generator finds nothing).
      if (backtrackNfa != null) {
        ReggieMatcher dfaHalf =
            recursiveDescent
                ? backtrackDfaHalf(pattern, analyzer, nfa, backtrackNfa, ast, caseInsensitive)
                : null;
        BACKTRACK_NFA_CACHE.putIfAbsent(
            cacheKey, new BacktrackEntry(backtrackNfa, dfaHalf, nameMap));
        noteRouting(
            graphemeBacktrack
                ? "GRAPHEME_BACKTRACK (composed grapheme pattern)"
                : dfaHalf != null
                    ? "BACKREF_BACKTRACK with DFA half (DFA boolean + backtracker spans)"
                    : "BACKREF_BACKTRACK (backreference, lookaround or recursive-descent pattern)");
        return BACKTRACK_NFA_CACHE.get(cacheKey).newMatcher(pattern);
      }
      if (graphemeBacktrack) {
        return fallbackOrThrow(
            pattern,
            "grapheme pattern cannot run on backtracker: " + backtrackRefusal,
            nameMap,
            options);
      }

      // 5. Check if we should use hybrid mode (DFA + NFA for groups).
      // This must run BEFORE the PIKEVM_CAPTURE / BITSTATE_CAPTURE early returns below: those
      // strategies were chosen because the tagged DFA couldn't track group spans, but the DFA
      // itself is still correct for boolean matching (matches/find). Hybrid mode lets the DFA
      // serve the boolean methods and the NFA serve match/findMatch. When no DFA is available
      // (dfaResult.dfa == null && result.dfa == null) or the DFA is anchor-diluted, hybrid is
      // skipped and the PIKEVM/BITSTATE early returns handle the pattern as before.
      if (!rdOneWay && groupCount > 0 && shouldUseHybrid(result)) {
        // Admission rule for PIKEVM/BITSTATE patterns (measured, RealCorpusScanBenchmark +
        // per-pattern sweeps, workspace-jb): \b/\B patterns stay out: the subset construction
        // drops per-position boundary context (SubsetConstructor.isPositionAnchor excludes
        // WORD_BOUNDARY/NON_WORD_BOUNDARY) without setting anchorConditionDiluted — the DFA-half
        // would over-accept across word boundaries (measured on the no-guard build:
        // \bname:(\S+) on "@peer.hostname:127.0.0.1" matched [10,24) where JDK finds no match).
        // Lazy-quantifier and alternation-priority patterns also stay out: their captureless
        // subset-DFA gives a longest end, not Perl's first-preference end, and the analyzer
        // leaves dfa == null for them, failing the availability check below.
        //
        // START-ANCHORED patterns are ADMITTED (re-admitted after the 10b1a43 experiment): their
        // earlier exclusion was a performance gate on the DFA-half — the generated DFA_SWITCH
        // matchesAtStart/findMatchEnd methods exceeded HotSpot's HugeMethodLimit (8000 bytecodes)
        // and ran INTERPRETED at ~120-200ns/char. DFASwitchBytecodeGenerator now buckets state
        // cases and factors accept-anchor blocks into per-accept helpers, so every generated
        // method compiles (measured headroom via -XX:-DontCompileHugeMethods: 20.8x). The NFA
        // half mirrors the standalone engine choice (newHybridNfaHalf: BitState for
        // BITSTATE_CAPTURE originals), keeping the capture path at BitState speed instead of
        // PikeVM (which measured 3.4x slower on the whole-line capture rescan).
        boolean skipHybrid = false;
        if (result.strategy == PatternAnalyzer.MatchingStrategy.PIKEVM_CAPTURE
            || result.strategy == PatternAnalyzer.MatchingStrategy.BITSTATE_CAPTURE
            || result.strategy == PatternAnalyzer.MatchingStrategy.RECURSIVE_DESCENT) {
          if (nfa != null && nfa.hasWordBoundaryAnchor()) {
            skipHybrid = true;
          }
          // Mirror the standalone PIKEVM/BITSTATE fallback guards (sections 3.6/3.7 below): a
          // pattern FallbackPatternDetector refuses for the NFA engines must not enter the
          // hybrid either — its nfa-half IS that engine (PikeVM for every hybrid-eligible
          // original: PIKEVM/BITSTATE originals per newHybridNfaHalf, and RECURSIVE_DESCENT
          // originals whose capture half is PikeVM). Without this, the priority-aware retry
          // could produce a DFA for a capture-divergent shape (nullable-nullable captures,
          // anchors in quantifiers, lazy quantifiers) whose standalone routing is
          // fallbackOrThrow — including lazy-RD shapes that today fall back to JDK.
          if (FallbackPatternDetector.needsFallback(
                  ast, PatternAnalyzer.MatchingStrategy.PIKEVM_CAPTURE)
              != null) {
            skipHybrid = true;
          }
        }
        if (!skipHybrid) {
          PatternAnalyzer.MatchingStrategyResult dfaResult = analyzer.analyzeAndRecommend(true);
          NFA lazyNfa = null;
          if (dfaResult.dfa == null) {
            // Priority-aware captureless retry: the standard analysis declines lazy-quantifier
            // patterns (the standard NFA build normalizes lazy to greedy, so its subset DFA
            // returns the longest end) and alternation/optional priority patterns (its DFA is
            // longest-match, not Java's first-preference). The retry rebuilds the NFA lazy-aware
            // for lazy originals and runs the ladder with leftmost-first thread pruning
            // (SubsetConstructor.setLeftmostFirst, anchor-free NFAs only): thread ranks then
            // express exactly the preference the NFA engine would, and the certification gate
            // (lazyCapturelessDfaIsUnsound) declines any DFA it cannot make sound — the caller
            // falls back to the pure NFA engine, the same result no retry would produce.
            lazyNfa = result.lazyNfa ? new ThompsonBuilder(true).build(ast, groupCount) : null;
            dfaResult = analyzer.analyzeAndRecommendPriorityAware(lazyNfa);
          }
          if (!dfaResult.anchorConditionDiluted && (dfaResult.dfa != null || result.dfa != null)) {
            ReggieMatcher hybrid =
                compileHybrid(
                    pattern,
                    ast,
                    nfa,
                    lazyNfa,
                    dfaResult,
                    result,
                    caseInsensitive,
                    options,
                    cacheKey,
                    nameMap);
            noteRouting("HYBRID_DFA (DFA boolean + NFA spans)");
            return hybrid;
          }
          // Hybrid DFA anchor-diluted or no DFA: fall through to NFA-only routing below.
        }
        // skipHybrid: fall through to PIKEVM/BITSTATE early returns below.
      }
      // 5.5. A RECURSIVE_DESCENT pattern with choice points that neither the backtracker (4.5) nor
      // the hybrid (5) runs is refused: the generator does not retry an alternation when the rest
      // of the pattern fails after it ((x)?(a|ab)c(?(1)y)(?>q)? on "abc": PCRE matches 0..3, the
      // generator finds nothing).
      if (recursiveDescent && !rdOneWay) {
        return fallbackOrThrow(
            pattern,
            "recursive-descent pattern with choice points in /"
                + pattern
                + "/: "
                + backtrackRefusal,
            nameMap,
            options);
      }
      // 3.6. PIKEVM_CAPTURE: cache the NFA + name map so every compile() call produces a fresh,
      // correctly-enriched PikeVMMatcher without re-parsing the pattern.
      // B16 guard: nullable group content under a nullable outer quantifier diverges even in PikeVM
      // (wrong last-iteration spans). This must be checked before the early return so patterns
      // arriving via the StateExplosionException path still fall back to JDK.
      if (result.strategy == PatternAnalyzer.MatchingStrategy.PIKEVM_CAPTURE) {
        String pikeVmFallbackReason = FallbackPatternDetector.needsFallback(ast, result.strategy);
        if (pikeVmFallbackReason != null) {
          return fallbackOrThrow(pattern, pikeVmFallbackReason, nameMap, options);
        }
        NFA pikeVmNfa = result.lazyNfa ? new ThompsonBuilder(true).build(ast, groupCount) : nfa;
        PIKEVM_NFA_CACHE.putIfAbsent(cacheKey, new PikeVMEntry(pikeVmNfa, nameMap));
        noteRouting("PIKEVM_CAPTURE");
        return PIKEVM_NFA_CACHE.get(cacheKey).newMatcher(pattern);
      }

      // 3.7. BITSTATE_CAPTURE: same caching shape as 3.6 above, but into BITSTATE_NFA_CACHE and a
      // BitStateMatcher. PatternAnalyzer only ever recommends BITSTATE_CAPTURE for patterns that
      // would otherwise have been PIKEVM_CAPTURE (see PatternAnalyzer#routeBitState), so it needs
      // the same FallbackPatternDetector guard.
      if (result.strategy == PatternAnalyzer.MatchingStrategy.BITSTATE_CAPTURE) {
        String bitStateFallbackReason = FallbackPatternDetector.needsFallback(ast, result.strategy);
        if (bitStateFallbackReason != null) {
          return fallbackOrThrow(pattern, bitStateFallbackReason, nameMap, options);
        }
        NFA bitStateNfa = result.lazyNfa ? new ThompsonBuilder(true).build(ast, groupCount) : nfa;
        BITSTATE_NFA_CACHE.putIfAbsent(
            cacheKey, new BitStateEntry(bitStateNfa, nameMap, result.usePosixLastMatch));
        noteRouting("BITSTATE_CAPTURE");
        return BITSTATE_NFA_CACHE.get(cacheKey).newMatcher(pattern);
      }

      // 6. Compute structural hash (64-bit cache key) + an independent verification hash.
      long structHash;
      long verifyHash;
      if (nfa != null) {
        structHash = StructuralHash.compute(result, nfa, caseInsensitive);
        verifyHash = StructuralHash.computeVerification(result, nfa, caseInsensitive);
      } else {
        structHash = StructuralHash.computeWithoutGroupCount(result);
        verifyHash = StructuralHash.computeVerificationWithoutGroupCount(result);
      }

      // 6. Check structural cache (level 2), verifying the hit before trusting it.
      // One-way RD classes are generated per pattern: the RD structural hash collides on
      // distinct patterns (epsilon vs \0, Group without atomic, Subroutine without the name).
      CachedStructure cached = rdOneWay ? null : STRUCTURE_CACHE.get(structHash);
      // Strategies whose generated method may exceed the JIT size limit and that overJitNative may
      // replace (with JDK fallback allowed).
      boolean overJitNativeCandidate =
          nfa != null
              && (result.strategy == PatternAnalyzer.MatchingStrategy.DFA_UNROLLED
                  || result.strategy == PatternAnalyzer.MatchingStrategy.DFA_UNROLLED_WITH_GROUPS
                  || result.strategy == PatternAnalyzer.MatchingStrategy.DFA_SWITCH
                  || result.strategy == PatternAnalyzer.MatchingStrategy.DFA_SWITCH_WITH_GROUPS
                  || result.strategy == PatternAnalyzer.MatchingStrategy.DFA_TABLE
                  || result.strategy == PatternAnalyzer.MatchingStrategy.LAZY_DFA
                  || result.strategy == PatternAnalyzer.MatchingStrategy.OPTIMIZED_NFA);
      Class<? extends ReggieMatcher> matcherClass = null;
      boolean cacheable = !rdOneWay;
      if (cached != null) {
        if (cached.verify == verifyHash) {
          if (options.has(ReggieOption.ALLOW_JDK_FALLBACK)
              && cached.largestMethodBytecodes > JIT_HUGE_METHOD_LIMIT) {
            // The size gate applies to verified hits too: without this, a strict compile that
            // cached an oversized class would hand it to a later fallback-enabled compile of the
            // same structure — the very compile that opted into the faster JDK matcher. The
            // overJitNative re-route of the cache-miss path below applies here too. One case
            // differs from that path: when overJitNative returns null and the JDK cannot parse the
            // pattern, this hit throws (fallbackOrThrow), while the miss path keeps the generated
            // matcher.
            ReggieMatcher overJit =
                overJitNative(
                    overJitNativeCandidate,
                    analyzer,
                    ast,
                    groupCount,
                    result.usePosixLastMatch,
                    cacheKey,
                    nameMap,
                    pattern,
                    options);
            if (overJit != null) {
              return overJit;
            }
            return fallbackOrThrow(pattern, OVER_JIT_LIMIT_REASON, nameMap, options);
          }
          matcherClass = cached.clazz; // verified structural match — safe to reuse
        } else {
          // 64-bit key collision across structurally distinct patterns (~astronomically rare).
          // Do NOT reuse the wrong class and do NOT evict the legitimate entry: regenerate the
          // correct class for this pattern (the per-pattern L1 caches will hold it). This converts
          // a would-be silent wrong answer into a correct (re-generated) result.
          cacheable = false;
          if (STRUCT_COLLISION_WARNED.compareAndSet(false, true)) {
            LOG.warning(
                "Reggie structural-cache key collision detected (verify-on-hit) for pattern '"
                    + pattern
                    + "'; regenerating to avoid a wrong matcher. This is expected to be vanishingly"
                    + " rare; if it recurs, StructuralHash needs more discriminating fields.");
          }
        }
      }

      if (matcherClass == null) {
        // 7. Cache miss (or collision): Generate bytecode and define hidden class
        if (totalDeadlineExceeded()) {
          return fallbackOrThrow(pattern, totalDeadlineReason(), nameMap, options);
        }
        byte[] bytecode;
        IndexOutOfBoundsException tooLarge = null;
        try {
          bytecode = generateBytecode(pattern, result, nfa, ast, caseInsensitive, rdOneWay);
        } catch (MethodTooLargeException | ClassTooLargeException e) {
          if (!rdOneWay) {
            throw e;
          }
          tooLarge = e;
          bytecode = null;
        }
        int largestMethod = bytecode == null ? Integer.MAX_VALUE : largestMethodBytecodes(bytecode);
        boolean overJitLimit =
            options.has(ReggieOption.ALLOW_JDK_FALLBACK) && largestMethod > JIT_HUGE_METHOD_LIMIT;
        if (rdOneWay && (tooLarge != null || overJitLimit)) {
          // Too large for one generated method or class, or too large to JIT where the JDK would be
          // used
          // instead: the JDK cannot parse a recursive-descent pattern, so run on the backtracker,
          // as without the one-way route (steps 3.5 and 4.5)
          BacktrackEntry entry = null;
          try {
            backtrackNfa = new ThompsonBuilder(true, true).build(ast, groupCount);
            if (BacktrackSupport.unsupportedFeature(backtrackNfa) == null
                && FallbackPatternDetector.needsFallback(ast, result.strategy, true) == null) {
              entry = new BacktrackEntry(backtrackNfa, nameMap);
            }
          } catch (UnsupportedOperationException buildFailure) {
            // A call target with no built instance, or the state cap: the backtracker cannot run it
          }
          if (entry != null) {
            BACKTRACK_NFA_CACHE.putIfAbsent(cacheKey, entry);
            noteRouting("BACKREF_BACKTRACK (recursive-descent method too large)");
            return BACKTRACK_NFA_CACHE.get(cacheKey).newMatcher(pattern);
          }
          if (tooLarge != null) {
            throw tooLarge;
          }
          // Otherwise keep the generated (interpreted) matcher
        } else if (overJitLimit) {
          // Generated method exceeds HotSpot's HugeMethodLimit (8000 bytecodes): the matcher
          // would run INTERPRETED (find-jit-hugemethodlimit: measured 20.8x/17.8x penalty via
          // -XX:-DontCompileHugeMethods on the same code). With JDK fallback allowed, the JDK
          // matcher is faster than an interpreted generated one; without the option we keep
          // the generated (correct, interpreted) matcher — the strict-compile contract
          // (native-or-throw) is unchanged and the refusal set does not grow.
          // A DFA, lazy-DFA or optimized-NFA strategy is first offered to overJitNative: the
          // Laurikari/JDK split and BitState run without a size-bound generated method.
          ReggieMatcher overJit =
              overJitNative(
                  overJitNativeCandidate,
                  analyzer,
                  ast,
                  groupCount,
                  result.usePosixLastMatch,
                  cacheKey,
                  nameMap,
                  pattern,
                  options);
          if (overJit != null) {
            return overJit;
          }
          try {
            return fallbackOrThrow(pattern, OVER_JIT_LIMIT_REASON, nameMap, options);
          } catch (UnsupportedPatternException jdkCannotParse) {
            // Keep the generated (interpreted) matcher, as without the option
          }
        }

        MethodHandles.Lookup hiddenLookup =
            LOOKUP.defineHiddenClass(
                bytecode,
                true, // initialize immediately
                MethodHandles.Lookup.ClassOption.NESTMATE);

        matcherClass = hiddenLookup.lookupClass().asSubclass(ReggieMatcher.class);

        // 8. Cache for future structurally-identical patterns (skip on a detected key collision).
        if (cacheable) {
          STRUCTURE_CACHE.put(
              structHash, new CachedStructure(matcherClass, verifyHash, largestMethod));
        }
      }

      // 8b. For strategies with mutable match state (NFA-backed, recursive descent): register a
      // factory in NFA_CLASS_CACHE so that compile() can skip L1 and always return a fresh
      // per-call instance. These matchers mutate instance fields (currentStates, nextStates,
      // lazyFindMode, …) during matching and are not safe to share across threads or calls. The
      // factory also captures the name map so that each fresh instance is fully enriched without
      // re-parsing the pattern.
      boolean nativeRichApi =
          StrategyJdkClassifier.classifyJdkDependency(result.strategy)
              == StrategyJdkClassifier.StrategyJdkClass.NATIVE;
      if (result.strategy.hasMutableMatchState()) {
        NFA_CLASS_CACHE.putIfAbsent(
            cacheKey, new NfaMatcherFactory(matcherClass, nameMap, nativeRichApi));
        // Return an enriched instance for this (first) call.
        return NFA_CLASS_CACHE.get(cacheKey).newInstance(pattern);
      }

      ReggieMatcher matcher = instantiateFromClass(matcherClass, pattern);
      if (nativeRichApi) {
        matcher.markNativeRichApi();
      }

      // 9. Inject name map and wrap for named group support
      if (!nameMap.isEmpty()) {
        matcher.setNameToIndex(nameMap);
        if (!matcher.embedsNameMap()) {
          matcher = new NameEnrichingMatcher(matcher);
        }
      }

      return matcher;

    } catch (MethodTooLargeException e) {
      // Very large patterns can exceed the JVM 64 KB per-method limit. DFASwitchBytecodeGenerator
      // mitigates this via STATE_SPLIT_THRESHOLD bucket-helper splitting; hitting this path for a
      // DFA_SWITCH* strategy indicates a STATE_SPLIT_THRESHOLD bug in DFASwitchBytecodeGenerator.
      // Other generators (e.g. NFABytecodeGenerator) do not yet implement splitting and may still
      // reach this path for extremely large alternations. Preserve drop-in behavior by falling back
      // to java.util.regex, and include the generated method and bytecode size in the warning so
      // the responsible generator can be identified and fixed.
      return fallbackOrThrow(
          pattern,
          "generated method too large: "
              + e.getClassName()
              + "."
              + e.getMethodName()
              + e.getDescriptor()
              + " codeSize="
              + e.getCodeSize(),
          null,
          options);
    } catch (ClassTooLargeException e) {
      // One method per node (RecursiveDescentBytecodeGenerator) can overflow the class constant
      // pool even when every method is within the limit
      return fallbackOrThrow(
          pattern,
          "generated class too large: "
              + e.getClassName()
              + " constantPoolCount="
              + e.getConstantPoolCount(),
          null,
          options);
    } catch (OutOfMemoryError oom) {
      // Compile-scope memory backstop, mirroring SubsetConstructor's determinization OOM
      // conversion: the partially-built structures (AST, NFA, emission buffers) are garbage on
      // unwind. Adversarial patterns (e.g. 1000-lookahead cascades) previously exhausted
      // multi-GB heaps during codegen and killed the host JVM; convert to the same graceful
      // explosion path the time budget uses (JDK fallback or UnsupportedPatternException).
      return fallbackOrThrow(
          pattern,
          "native compile exhausted memory (pattern too large to generate natively)",
          null,
          options);
    } catch (RegexParser.UnsupportedPatternException | UnsupportedOperationException e) {
      // Parse-time construct refusals (e.g. variable-width lookbehind) must honor
      // ALLOW_JDK_FALLBACK like every engine-level refusal — the drop-in contract is zero
      // functional refusals when the option is set. nameMap is unavailable here (the parse
      // failed); the JDK fallback matcher serves groups from java.util.regex directly.
      return fallbackOrThrow(
          pattern, "Unsupported regex pattern: " + pattern + ": " + e.getMessage(), null, options);
    } catch (UnsupportedPatternException e) {
      throw e;
    } catch (RegexParser.ParseException e) {
      // Parser reported a structural error — expose as PatternSyntaxException so callers
      // receive a typed, documented exception rather than a generic RuntimeException.
      throw new PatternSyntaxException(e.getMessage(), pattern, -1);
    } catch (PatternSyntaxException e) {
      // Re-throw PatternSyntaxException as-is
      throw e;
    } catch (Exception e) {
      // Wrap other exceptions
      throw new RuntimeException("Failed to compile pattern: " + pattern, e);
    }
  }

  enum NamedOnlyLtsRejection {
    UNSUPPORTED_FLAGS,
    SOURCE_INLINE_MODIFIER,
    PARSE_FAILURE,
    PLAN_UNAVAILABLE,
    MISSING_NAMED_CAPTURE,
    PROFILE_INELIGIBLE
  }

  enum FullCaptureLtsRejection {
    UNSUPPORTED_FLAGS,
    SOURCE_INLINE_MODIFIER,
    PARSE_FAILURE,
    PLAN_UNAVAILABLE,
    MISSING_CAPTURE,
    PROFILE_INELIGIBLE
  }

  /** Result of a linear-token-sequence admission attempt: exactly one of matcher/rejection. */
  record Compilation<R>(LinearTokenSequenceMatcher matcher, R rejection) {
    Compilation {
      if ((matcher == null) == (rejection == null)) {
        throw new IllegalArgumentException("exactly one of matcher or rejection is required");
      }
    }

    static <R> Compilation<R> admitted(LinearTokenSequenceMatcher matcher) {
      return new Compilation<>(matcher, null);
    }

    static <R> Compilation<R> rejected(R rejection) {
      return new Compilation<>(null, rejection);
    }
  }

  /**
   * Direct native LTS admission that preserves every source capture only when every boundary is
   * represented by one deterministic plan operation. This path must not use general compilation or
   * its caches.
   */
  static Compilation<FullCaptureLtsRejection> tryCompileFullCaptureLinearTokenSequence(
      String source, int flags) {
    if (flags != 0 && flags != ReggieFlags.DOTALL) {
      return Compilation.<FullCaptureLtsRejection>rejected(
          FullCaptureLtsRejection.UNSUPPORTED_FLAGS);
    }
    if (hasSourceInlineModifier(source)) {
      return Compilation.<FullCaptureLtsRejection>rejected(
          FullCaptureLtsRejection.SOURCE_INLINE_MODIFIER);
    }
    boolean dotAll = flags == ReggieFlags.DOTALL;
    try {
      RegexParser parser = new RegexParser();
      RegexNode ast = parser.parse(dotAll ? "(?s)" + source : source);
      CaptureProjection.FullCaptureLayout layout = CaptureProjection.fullCaptureLayout(ast);
      if (layout == null) {
        return Compilation.<FullCaptureLtsRejection>rejected(
            FullCaptureLtsRejection.MISSING_CAPTURE);
      }
      LinearTokenSequencePlan plan =
          LinearTokenSequencePlan.from(PatternCategorizer.categorize(ast)).orElse(null);
      if (plan == null) {
        return Compilation.<FullCaptureLtsRejection>rejected(
            FullCaptureLtsRejection.PLAN_UNAVAILABLE);
      }
      if (!CaptureBoundaryAnalysis.hasExactCaptureLayout(plan, layout.indexes())
          || !CaptureBoundaryAnalysis.hasOnlyDirectCaptureOps(plan)) {
        return Compilation.<FullCaptureLtsRejection>rejected(
            FullCaptureLtsRejection.MISSING_CAPTURE);
      }
      if (!CaptureBoundaryAnalysis.hasDeterministicCaptureBoundaries(
              plan, LinearTokenSequenceMatcher.HTTP_VERSION_LITERAL)
          || !isRuntimeExecutableLinearTokenSequence(dotAll, plan)) {
        return Compilation.<FullCaptureLtsRejection>rejected(
            FullCaptureLtsRejection.PROFILE_INELIGIBLE);
      }
      return Compilation.<FullCaptureLtsRejection>admitted(
          new LinearTokenSequenceMatcher(
              source, plan, layout.groupCount(), parser.getGroupNameMap()));
    } catch (RegexParser.ParseException e) {
      return Compilation.<FullCaptureLtsRejection>rejected(FullCaptureLtsRejection.PARSE_FAILURE);
    } catch (UnsupportedOperationException | IllegalStateException e) {
      return Compilation.<FullCaptureLtsRejection>rejected(
          FullCaptureLtsRejection.PLAN_UNAVAILABLE);
    } catch (StackOverflowError e) {
      return Compilation.<FullCaptureLtsRejection>rejected(
          FullCaptureLtsRejection.PLAN_UNAVAILABLE);
    }
  }

  static Compilation<NamedOnlyLtsRejection> tryCompileNamedOnlyLinearTokenSequence(
      String source, int flags) {
    if (flags != 0 && flags != ReggieFlags.DOTALL) {
      return Compilation.<NamedOnlyLtsRejection>rejected(NamedOnlyLtsRejection.UNSUPPORTED_FLAGS);
    }
    if (hasSourceInlineModifier(source)) {
      return Compilation.<NamedOnlyLtsRejection>rejected(
          NamedOnlyLtsRejection.SOURCE_INLINE_MODIFIER);
    }
    boolean dotAll = flags == ReggieFlags.DOTALL;
    String parsePattern = dotAll ? "(?s)" + source : source;
    try {
      RegexParser parser = new RegexParser();
      RegexNode ast =
          CaptureProjection.preserveNamedAndSemanticCaptures(parser.parse(parsePattern));
      Map<String, Integer> nameMap = parser.getGroupNameMap();
      return admitNamedOnlyLinearTokenSequence(
          source, ast, nameMap, new LinearTokenSequenceAdmission(true, dotAll));
    } catch (RegexParser.ParseException e) {
      return Compilation.<NamedOnlyLtsRejection>rejected(NamedOnlyLtsRejection.PARSE_FAILURE);
    } catch (UnsupportedOperationException | IllegalStateException e) {
      return Compilation.<NamedOnlyLtsRejection>rejected(NamedOnlyLtsRejection.PLAN_UNAVAILABLE);
    } catch (StackOverflowError e) {
      return Compilation.<NamedOnlyLtsRejection>rejected(NamedOnlyLtsRejection.PLAN_UNAVAILABLE);
    }
  }

  private static ReggieMatcher tryCompileLinearTokenSequence(
      String pattern,
      RegexNode ast,
      Map<String, Integer> nameMap,
      LinearTokenSequenceAdmission admission) {
    if (!admission.isEligible()) {
      return null;
    }
    ReggieMatcher m = admitNamedOnlyLinearTokenSequence(pattern, ast, nameMap, admission).matcher();
    if (m != null && !m.embedsNameMap()) {
      m = new NameEnrichingMatcher(m);
    }
    return m;
  }

  private static Compilation<NamedOnlyLtsRejection> admitNamedOnlyLinearTokenSequence(
      String pattern,
      RegexNode ast,
      Map<String, Integer> nameMap,
      LinearTokenSequenceAdmission admission) {
    LinearTokenSequencePlan plan =
        LinearTokenSequencePlan.from(PatternCategorizer.categorize(ast)).orElse(null);
    if (plan == null) {
      return Compilation.<NamedOnlyLtsRejection>rejected(NamedOnlyLtsRejection.PLAN_UNAVAILABLE);
    }
    if (!plan.coversCaptureIndexes(nameMap.values())) {
      return Compilation.<NamedOnlyLtsRejection>rejected(
          NamedOnlyLtsRejection.MISSING_NAMED_CAPTURE);
    }
    if (!isRuntimeExecutableLinearTokenSequence(admission.isDotAll(), plan)) {
      return Compilation.<NamedOnlyLtsRejection>rejected(NamedOnlyLtsRejection.PROFILE_INELIGIBLE);
    }
    return Compilation.<NamedOnlyLtsRejection>admitted(
        new LinearTokenSequenceMatcher(pattern, plan, GroupCounter.count(pattern), nameMap));
  }

  private static boolean isRuntimeExecutableLinearTokenSequence(
      boolean dotAll, LinearTokenSequencePlan plan) {
    RuntimeExecutability executability = new RuntimeExecutability();
    if (!isRuntimeExecutableLinearTokenSequence(plan.ops(), executability)) return false;
    return !executability.requiresDotAll || dotAll;
  }

  private static final class RuntimeExecutability {
    boolean requiresDotAll;
  }

  private static boolean isRuntimeExecutableLinearTokenSequence(
      List<LinearTokenSequencePlan.Op> ops, RuntimeExecutability executability) {
    for (int i = 0; i < ops.size(); i++) {
      LinearTokenSequencePlan.Op op = ops.get(i);
      if (op.kind() == LinearTokenSequencePlan.OpKind.ANCHOR) return false;
      if (op.kind() == LinearTokenSequencePlan.OpKind.SKIP_ANY
          || op.kind() == LinearTokenSequencePlan.OpKind.CAPTURE_BRACKETED_WORD_AFTER_SKIP) {
        executability.requiresDotAll = true;
      }
      if ((op.kind() == LinearTokenSequencePlan.OpKind.SKIP_ANY
              || op.kind() == LinearTokenSequencePlan.OpKind.SKIP_ANY_EXCEPT_NEWLINE)
          && i != ops.size() - 1) {
        return false;
      }
      if (op.kind() == LinearTokenSequencePlan.OpKind.SKIP_ANY_EXCEPT_NEWLINE && ops.size() == 1) {
        return false;
      }
      if (op.kind() == LinearTokenSequencePlan.OpKind.OPTIONAL_SEQUENCE) {
        if (i + 1 < ops.size() && canOptionalPresentBranchStealFollowingInput(op, ops.get(i + 1))) {
          return false;
        }
        if (!isRuntimeExecutableLinearTokenSequence(op.children(), executability)) return false;
      }
    }
    return true;
  }

  private static boolean canOptionalPresentBranchStealFollowingInput(
      LinearTokenSequencePlan.Op optional, LinearTokenSequencePlan.Op next) {
    if (optional.children().isEmpty()) return false;
    LinearTokenSequencePlan.Op first = optional.children().get(0);
    if (first.kind() == LinearTokenSequencePlan.OpKind.LITERAL
        && next.kind() == LinearTokenSequencePlan.OpKind.LITERAL) {
      return !first.literal().isEmpty()
          && !next.literal().isEmpty()
          && first.literal().charAt(0) == next.literal().charAt(0);
    }
    return false;
  }

  /**
   * Check if the strategy would benefit from hybrid mode. Hybrid mode uses DFA for fast matching
   * and NFA for group extraction.
   */
  private static boolean shouldUseHybrid(PatternAnalyzer.MatchingStrategyResult result) {
    // Hybrid is only useful when we'd normally use NFA just because of groups
    // If we're already using NFA for other reasons (backrefs, state explosion),
    // there's no benefit from hybrid
    if (result.strategy == PatternAnalyzer.MatchingStrategy.OPTIMIZED_NFA) {
      return true;
    }
    // Also use hybrid for DFA strategies that need POSIX last-match semantics
    // DFA can't track groups correctly in quantified contexts, so we use NFA
    if (result.usePosixLastMatch) {
      return true;
    }
    // PIKEVM_CAPTURE / BITSTATE_CAPTURE patterns landed on an NFA strategy because the tagged
    // DFA couldn't track group spans (capture-ambiguous, quantified-alt-with-group, etc.). The
    // DFA itself is still correct for boolean matching (matches/find) — only group extraction
    // needs the NFA. Hybrid mode lets the DFA serve the boolean methods and the NFA serve
    // match/findMatch. The compileHybrid path falls back to pure NFA when no DFA is available,
    // and the caller-side guard (dfaResult.dfa != null || result.dfa != null) skips hybrid when
    // neither path produced a DFA, preserving the current PIKEVM/BITSTATE routing.
    if (result.strategy == PatternAnalyzer.MatchingStrategy.PIKEVM_CAPTURE
        || result.strategy == PatternAnalyzer.MatchingStrategy.BITSTATE_CAPTURE) {
      return true;
    }
    // RECURSIVE_DESCENT originals that landed there only because the DFA cannot track give-back
    // capture spans (requiresBacktrackingForGroups: a([bc]*)(c+d) must give back chars): the
    // captureless DFA serves boolean find, PikeVM serves captures with thread-priority give-back.
    // Hard RD features (subroutines, conditionals, quantified backrefs, lookaround) never produce
    // a captureless DFA — the availability check at the call site filters them — and the
    // needsFallback guard keeps lazy-RD shapes on their JDK-fallback routing.
    if (result.strategy == PatternAnalyzer.MatchingStrategy.RECURSIVE_DESCENT) {
      return true;
    }
    return false;
  }

  /**
   * The captureless DFA half for a recursive-descent pattern routed to the backtracker, or null.
   * Such patterns reach the backtracker only because their capture spans need give-back; whether
   * and where a match starts does not depend on the spans, so a DFA over the same language answers
   * matches()/find()/findFrom() while the backtracker keeps computing the spans. Returns null when
   * the backtracker NFA carries a construct a DFA does not express (backreference, lookaround,
   * conditional, subroutine call, atomic group or possessive quantifier), when the pattern has a
   * word boundary (the subset construction drops the boundary context, see the hybrid admission
   * rule in compileInternal), when the captureless analysis yields no DFA strategy or an
   * anchor-diluted one, and when the generated class has a method over {@link
   * #JIT_HUGE_METHOD_LIMIT}.
   */
  private static ReggieMatcher backtrackDfaHalf(
      String pattern,
      PatternAnalyzer analyzer,
      NFA nfa,
      NFA backtrackNfa,
      RegexNode ast,
      boolean caseInsensitive)
      throws Exception {
    if (nfa == null || nfa.hasWordBoundaryAnchor()) {
      return null;
    }
    for (NFA.NFAState s : backtrackNfa.getStates()) {
      if (s.backrefCheck != null
          || s.assertionType != null
          || s.conditionalGroup != null
          || s.callTarget >= 0
          || s.atomicEntry >= 0
          || s.atomicExit >= 0) {
        return null;
      }
    }
    PatternAnalyzer.MatchingStrategyResult dfaResult = analyzer.analyzeAndRecommend(true);
    if (dfaResult.dfa == null
        || dfaResult.anchorConditionDiluted
        || dfaResult.dfa.isLeftmostFirstPruned()
        || dfaResult.strategy == PatternAnalyzer.MatchingStrategy.RECURSIVE_DESCENT
        || isNfaBacked(dfaResult.strategy)) {
      return null;
    }
    byte[] bytecode = generateBytecode(pattern, dfaResult, nfa, ast, caseInsensitive);
    if (largestMethodBytecodes(bytecode) > JIT_HUGE_METHOD_LIMIT) {
      return null;
    }
    return instantiateMatcher(bytecode, pattern);
  }

  /** Compile a hybrid matcher: DFA for fast matching, NFA for group extraction. */
  private static ReggieMatcher compileHybrid(
      String pattern,
      RegexNode ast,
      NFA nfa,
      NFA lazyNfa,
      PatternAnalyzer.MatchingStrategyResult dfaResult,
      PatternAnalyzer.MatchingStrategyResult originalResult,
      boolean caseInsensitive,
      ReggieOptions options,
      CompilationKey cacheKey,
      Map<String, Integer> nameMap)
      throws Exception {
    // dfaResult is pre-computed by compileInternal; anchor-diluted patterns are pre-filtered.
    // When dfaResult.dfa==null but originalResult.dfa!=null, use original DFA for booleans + NFA.
    // nfaHalf(): mirrors the non-hybrid engine choice — BITSTATE_CAPTURE originals get
    // BitStateMatcher (with the Laurikari TDFA trial, like the standalone factory), PIKEVM_CAPTURE
    // originals keep PikeVMMatcher. Measured on the suppressed-kind shape: PikeVM costs 45.5us
    // vs BitState 13.5us on the 162-char capture path — picking PikeVM for both was 3.4x slower
    // than the engine the hybrid replaced (10b1a43 flip, reverted 2db164b). RECURSIVE_DESCENT
    // originals also take PikeVM: they landed on RD only for capture give-back (thread priority
    // is the universal capture engine; OPTIMIZED_NFA shares the give-back bugs).
    boolean usePikeVm =
        originalResult.strategy == PatternAnalyzer.MatchingStrategy.PIKEVM_CAPTURE
            || originalResult.strategy == PatternAnalyzer.MatchingStrategy.BITSTATE_CAPTURE
            || originalResult.strategy == PatternAnalyzer.MatchingStrategy.RECURSIVE_DESCENT;
    //
    // lazyNfa != null iff originalResult.lazyNfa: the lazy-aware rebuild the standalone
    // PikeVM/BitState paths use. Every NFA-consuming use below MUST run on the same NFA its
    // analysis/DFA was built from: lazy captures and a lazy-certified DFA half take lazyNfa,
    // originalResult.dfa (only produced by the standard-NFA analysis) takes the standard nfa.
    // For a lazy originalResult, originalResult.dfa == null always (the analyzer's lazy gate),
    // so the original-DFA branch below only ever runs on the standard NFA. (RECURSIVE_DESCENT
    // originals never carry lazyNfa — lazy-RD shapes are skipHybrid via the needsFallback guard.)
    NFA captureNfa = (originalResult.lazyNfa && lazyNfa != null) ? lazyNfa : nfa;
    NFA dfaHalfNfa = lazyNfa != null && originalResult.dfa == null ? lazyNfa : nfa;
    if (dfaResult.dfa == null) {
      if (originalResult.dfa != null) {
        // Use the original DFA for boolean matching, NFA for group extraction.
        byte[] dfaBytecode = generateBytecode(pattern, originalResult, nfa, ast, caseInsensitive);
        ReggieMatcher dfaMatcher = instantiateMatcher(dfaBytecode, pattern);
        Class<? extends ReggieMatcher> nfaHalfClass =
            usePikeVm
                ? null
                : defineMatcherClass(
                    generateBytecode(
                        pattern,
                        optimizedNfaHalfResult(originalResult),
                        nfa,
                        ast,
                        caseInsensitive));
        return hybridEntry(
            pattern,
            cacheKey,
            dfaMatcher,
            captureNfa,
            originalResult,
            nfaHalfClass,
            false,
            nameMap);
      }
      // No DFA available: fall back to pure NFA (same engine the standalone path builds).
      if (usePikeVm) {
        return hybridEntry(
            pattern, cacheKey, null, captureNfa, originalResult, null, false, nameMap);
      }
      Class<? extends ReggieMatcher> nfaHalfClass =
          defineMatcherClass(
              generateBytecode(
                  pattern, optimizedNfaHalfResult(originalResult), nfa, ast, caseInsensitive));
      return hybridEntry(
          pattern, cacheKey, null, captureNfa, originalResult, nfaHalfClass, false, nameMap);
    }

    // 2. Generate DFA matcher (for fast matching). dfaHalfNfa: the lazy-aware NFA when the
    // captureless DFA came from the lazy retry, the standard NFA otherwise (analysis and
    // bytecode must share one NFA's state identities).
    byte[] dfaBytecode = generateBytecode(pattern, dfaResult, dfaHalfNfa, ast, caseInsensitive);
    if (largestMethodBytecodes(dfaBytecode) > JIT_HUGE_METHOD_LIMIT) {
      // An oversized dfa-half would run interpreted (see JIT_HUGE_METHOD_LIMIT) — slower than
      // the engine it replaced. Serve the NFA half alone (the same engine the standalone
      // routing builds). The nfa-half generation below runs unchanged.
      dfaBytecode = null;
    }
    ReggieMatcher dfaMatcher =
        dfaBytecode == null ? null : instantiateMatcher(dfaBytecode, pattern);

    // 3. Generate NFA matcher (for group extraction). For PIKEVM/BITSTATE originals, the
    // hybrid nfa-half mirrors the non-hybrid engine choice (newHybridNfaHalf: BitState for
    // BITSTATE_CAPTURE with the Laurikari TDFA trial, PikeVM for PIKEVM_CAPTURE) —
    // OPTIMIZED_NFA has known bugs with anchors in quantified groups, optional prefixes, and
    // POSIX last-match that PikeVM handles correctly. The DFA fast path serves
    // matches()/find(); the NFA half serves match()/findMatch().
    Class<? extends ReggieMatcher> nfaHalfClass =
        usePikeVm
            ? null
            : defineMatcherClass(
                generateBytecode(
                    pattern, optimizedNfaHalfResult(originalResult), nfa, ast, caseInsensitive));

    // 4. Return hybrid matcher. lazyFind: a pruned (leftmost-first) dfa-half encodes search
    // semantics — boolean matches() and anchored spans are path-existence questions the pruned
    // DFA can false-negative on, so they route to the NFA half (see HybridMatcher.lazyFind).
    // The DFA carries the pruning marker (alternation-priority and lazy retries alike).
    return hybridEntry(
        pattern,
        cacheKey,
        dfaMatcher,
        captureNfa,
        originalResult,
        nfaHalfClass,
        dfaResult.dfa.isLeftmostFirstPruned(),
        nameMap);
  }

  /** The OPTIMIZED_NFA analysis result the generated nfa-half is built from. */
  private static PatternAnalyzer.MatchingStrategyResult optimizedNfaHalfResult(
      PatternAnalyzer.MatchingStrategyResult originalResult) {
    return new PatternAnalyzer.MatchingStrategyResult(
        PatternAnalyzer.MatchingStrategy.OPTIMIZED_NFA,
        null,
        null,
        false,
        originalResult.requiredLiterals,
        originalResult.lookaheadGreedyInfo,
        originalResult.usePosixLastMatch);
  }

  /** Defines the generated matcher class without instantiating it (see HybridEntry). */
  private static Class<? extends ReggieMatcher> defineMatcherClass(byte[] bytecode)
      throws Exception {
    MethodHandles.Lookup hiddenLookup =
        LOOKUP.defineHiddenClass(bytecode, true, MethodHandles.Lookup.ClassOption.NESTMATE);
    return hiddenLookup.lookupClass().asSubclass(ReggieMatcher.class);
  }

  /**
   * Builds a fresh matcher from a hybrid entry, converting the reflective nfa-half instantiation
   * into an unchecked failure: by the time an entry exists its class was already defined and
   * instantiated once, so reconstruction can only fail through an internal invariant violation.
   */
  private static ReggieMatcher newHybridMatcher(HybridEntry entry, String pattern) {
    try {
      return entry.newMatcher(pattern);
    } catch (Exception e) {
      throw new IllegalStateException("hybrid matcher reconstruction failed for " + pattern, e);
    }
  }

  /** Registers the hybrid entry under {@code cacheKey} and returns a fresh matcher from it. */
  private static ReggieMatcher hybridEntry(
      String pattern,
      CompilationKey cacheKey,
      ReggieMatcher dfaMatcher,
      NFA captureNfa,
      PatternAnalyzer.MatchingStrategyResult originalResult,
      Class<? extends ReggieMatcher> nfaHalfClass,
      boolean pruned,
      Map<String, Integer> nameMap)
      throws Exception {
    HybridEntry entry =
        new HybridEntry(dfaMatcher, captureNfa, originalResult, nfaHalfClass, pruned, nameMap);
    HYBRID_CACHE.putIfAbsent(cacheKey, entry);
    return HYBRID_CACHE.get(cacheKey).newMatcher(pattern);
  }

  /**
   * Hybrid NFA half for capture extraction (see compileHybrid). BITSTATE_CAPTURE originals get
   * BitStateMatcher with the Laurikari TDFA trial, exactly like the standalone factory;
   * PIKEVM_CAPTURE originals keep PikeVMMatcher (the analyzer routed them away from BitState for a
   * reason). Built bare: HybridMatcher.enrich applies the name map to the OUTER result, so the
   * halves don't need name enrichment.
   */
  /**
   * Names the first NFA feature the counted-loop backtracker cannot execute, or {@code null} when
   * the NFA uses only constructs it implements (consuming states, group boundaries, backrefs,
   * anchors, counted-loop markers). Lookaround/word-boundary assertions, conditionals and atomic
   * groups are encoded as states only the PikeVM/BitState/generator engines interpret.
   */
  private static String countedLoopUnsupportedFeature(NFA nfa) {
    for (NFA.NFAState s : nfa.getStates()) {
      if (s.assertionType != null) {
        return "a lookaround assertion";
      }
      if (s.conditionalGroup != null) {
        return "a conditional (?(n)...)";
      }
      if (s.atomicEntry >= 0 || s.atomicExit >= 0) {
        return "an atomic group";
      }
    }
    return null;
  }

  /** Instantiate a matcher from bytecode. The pattern string is passed to the constructor. */
  private static ReggieMatcher instantiateMatcher(byte[] bytecode, String pattern)
      throws Exception {
    // Debug: Save bytecode before loading if REGGIE_DEBUG_BYTECODE env var is set
    String debugDir = System.getenv("REGGIE_DEBUG_BYTECODE");
    if (debugDir != null) {
      try {
        java.nio.file.Path dir = java.nio.file.Paths.get(debugDir);
        java.nio.file.Files.createDirectories(dir);
        String safePattern =
            pattern.replaceAll("[^a-zA-Z0-9]", "_").substring(0, Math.min(50, pattern.length()));
        java.nio.file.Path classFile = dir.resolve("ReggieMatcher_" + safePattern + ".class");
        java.nio.file.Files.write(classFile, bytecode);
        System.err.println("DEBUG: Saved bytecode to " + classFile);
      } catch (Exception e) {
        System.err.println("DEBUG: Failed to save bytecode: " + e.getMessage());
      }
    }

    MethodHandles.Lookup hiddenLookup =
        LOOKUP.defineHiddenClass(bytecode, true, MethodHandles.Lookup.ClassOption.NESTMATE);
    Class<?> hiddenClass = hiddenLookup.lookupClass();
    Constructor<?> ctor = hiddenClass.getDeclaredConstructor(String.class);
    return (ReggieMatcher) ctor.newInstance(pattern);
  }

  /**
   * Instantiate a matcher from an already-loaded class. Used for structural cache hits. Note: The
   * class must have a constructor that accepts a String pattern parameter.
   */
  private static ReggieMatcher instantiateFromClass(
      Class<? extends ReggieMatcher> matcherClass, String pattern) throws Exception {
    Constructor<? extends ReggieMatcher> ctor = matcherClass.getDeclaredConstructor(String.class);
    return ctor.newInstance(pattern);
  }

  /**
   * Instantiate a matcher from a compiled class, wrapping checked exceptions as runtime exceptions.
   * Used on the fast path in compile() where the class is already known to be valid.
   */
  private static ReggieMatcher instantiateFromClassUnchecked(
      Class<? extends ReggieMatcher> matcherClass, String pattern) {
    try {
      Constructor<? extends ReggieMatcher> ctor = matcherClass.getDeclaredConstructor(String.class);
      return ctor.newInstance(pattern);
    } catch (Exception e) {
      throw new RuntimeException("Failed to instantiate matcher for pattern: " + pattern, e);
    }
  }

  /**
   * Returns true for matching strategies whose generated bytecode reads and writes shared instance
   * fields (currentStates, nextStates, epsilonProcessed, configGroupStarts) during matching.
   * Instances of these matchers must not be shared across threads or sequential compile() calls.
   */
  /**
   * True when every match must span the whole region: all paths start-anchored AND the pattern
   * carries an end-class anchor. The hybrid substring-narrowing trick cannot pay for such patterns
   * (the DFA span always covers the full region), so findMatchFrom delegates to the NFA matcher
   * instead — see HybridMatcher.wholeLineAnchored.
   */
  private static boolean wholeLineAnchored(NFA nfa) {
    return nfa != null && nfa.requiresStartAnchor() && nfa.hasEndAnchor();
  }

  /** True if the NFA contains any anchor states (^, $, \A, \Z, \z, \b, \B). */
  private static boolean nfaHasAnchor(NFA nfa) {
    for (NFA.NFAState s : nfa.getStates()) {
      if (s.anchor != null) return true;
    }
    return false;
  }

  private static boolean isNfaBacked(PatternAnalyzer.MatchingStrategy strategy) {
    switch (strategy) {
      case PIKEVM_CAPTURE:
      case OPTIMIZED_NFA:
      case OPTIMIZED_NFA_WITH_BACKREFS:
      case OPTIMIZED_NFA_WITH_LOOKAROUND:
      case HYBRID_DFA_LOOKAHEAD:
      case SPECIALIZED_MULTIPLE_LOOKAHEADS:
      case SPECIALIZED_LITERAL_LOOKAHEADS:
      case LAZY_DFA:
      case BITSTATE_CAPTURE:
      case GRAPHEME_BACKTRACK:
        return true;
      default:
        return false;
    }
  }

  private static byte[] generateBytecode(
      String pattern,
      PatternAnalyzer.MatchingStrategyResult result,
      NFA nfa,
      RegexNode ast,
      boolean caseInsensitive) {
    return generateBytecode(pattern, result, nfa, ast, caseInsensitive, false);
  }

  /**
   * Generate bytecode for the matcher class using the selected strategy. {@code rdOneWay} drops the
   * backtracking limits of the recursive-descent generator.
   */
  private static byte[] generateBytecode(
      String pattern,
      PatternAnalyzer.MatchingStrategyResult result,
      NFA nfa,
      RegexNode ast,
      boolean caseInsensitive,
      boolean rdOneWay) {
    // Generate unique class name (UUID-based to avoid conflicts)
    String className = "ReggieMatcher$" + UUID.randomUUID().toString().replace("-", "");

    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);

    // Class declaration: public final class XXX extends ReggieMatcher [implements NfaStep]
    String[] ifaces =
        switch (result.strategy) {
          case LAZY_DFA -> new String[] {"com/datadoghq/reggie/runtime/NfaStep"};
          // linStep/linStartAccepts for DFALinearFind (emitted with matchesAtStart)
          case DFA_UNROLLED,
              DFA_UNROLLED_WITH_ASSERTIONS,
              DFA_UNROLLED_WITH_GROUPS,
              DFA_SWITCH,
              DFA_SWITCH_WITH_ASSERTIONS,
              DFA_SWITCH_WITH_GROUPS ->
              new String[] {"com/datadoghq/reggie/runtime/DFALinearFind$Stepper"};
          default -> null;
        };
    cw.visit(
        V21,
        ACC_PUBLIC | ACC_FINAL | ACC_SUPER,
        "com/datadoghq/reggie/runtime/" + className,
        null,
        "com/datadoghq/reggie/runtime/ReggieMatcher",
        ifaces);

    // RECURSIVE_DESCENT strategy doesn't require additional instance fields
    // Fields are managed within the recursive parser methods

    // Generate constructor (with NFA state initialization for NFA-based strategies)
    boolean needsNFAState =
        result.strategy == PatternAnalyzer.MatchingStrategy.OPTIMIZED_NFA
            || result.strategy == PatternAnalyzer.MatchingStrategy.OPTIMIZED_NFA_WITH_BACKREFS
            || result.strategy == PatternAnalyzer.MatchingStrategy.OPTIMIZED_NFA_WITH_LOOKAROUND
            || result.strategy == PatternAnalyzer.MatchingStrategy.HYBRID_DFA_LOOKAHEAD
            || result.strategy == PatternAnalyzer.MatchingStrategy.SPECIALIZED_MULTIPLE_LOOKAHEADS
            || result.strategy == PatternAnalyzer.MatchingStrategy.SPECIALIZED_LITERAL_LOOKAHEADS
            || result.strategy == PatternAnalyzer.MatchingStrategy.LAZY_DFA;
    boolean needsRecursiveDescent =
        result.strategy == PatternAnalyzer.MatchingStrategy.RECURSIVE_DESCENT;
    generateConstructor(cw, pattern, className, needsNFAState, needsRecursiveDescent, nfa, ast);

    // Generate methods based on strategy (reuse existing generators)
    switch (result.strategy) {
      case STATELESS_LOOP:
        PatternAnalyzer.StatelessPatternInfo statelessInfo =
            (PatternAnalyzer.StatelessPatternInfo) result.patternInfo;
        StatelessLoopBytecodeGenerator statelessGen =
            new StatelessLoopBytecodeGenerator(statelessInfo);
        statelessGen.generateHelperMethods(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        statelessGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case SPECIALIZED_LITERAL_ALTERNATION:
        PatternAnalyzer.LiteralAlternationInfo literalAltInfo =
            (PatternAnalyzer.LiteralAlternationInfo) result.patternInfo;
        LiteralAlternationTrieGenerator literalAltGen =
            new LiteralAlternationTrieGenerator(literalAltInfo, nfa.getGroupCount());
        literalAltGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalAltGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalAltGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalAltGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalAltGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalAltGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalAltGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalAltGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalAltGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case GREEDY_SUFFIX:
        new GreedySuffixBytecodeGenerator((GreedySuffixInfo) result.patternInfo)
            .generateAll(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case SPECIALIZED_GREEDY_CHARCLASS:
        PatternAnalyzer.GreedyCharClassInfo greedyInfo =
            (PatternAnalyzer.GreedyCharClassInfo) result.patternInfo;
        GreedyCharClassBytecodeGenerator greedyGen =
            new GreedyCharClassBytecodeGenerator(greedyInfo, nfa.getGroupCount());
        greedyGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        greedyGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        greedyGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        greedyGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        greedyGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        greedyGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        greedyGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        greedyGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        greedyGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case BITSTATE_BYTECODE:
        PatternAnalyzer.PrefixGuardedScanInfo prefixGuardedInfo =
            (PatternAnalyzer.PrefixGuardedScanInfo) result.patternInfo;
        BitStateBytecodeGenerator bitStateGen =
            new BitStateBytecodeGenerator(prefixGuardedInfo, nfa.getGroupCount());
        bitStateGen.generateAll(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case DETERMINISTIC_CHAIN_BYTECODE:
        PatternAnalyzer.DeterministicChainInfo chainInfo =
            (PatternAnalyzer.DeterministicChainInfo) result.patternInfo;
        DeterministicChainBytecodeGenerator chainGen =
            new DeterministicChainBytecodeGenerator(chainInfo, nfa.getGroupCount());
        chainGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        chainGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        chainGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        chainGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        chainGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        chainGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        chainGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        chainGen.generateFallbackSupport(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case SPECIALIZED_MULTI_GROUP_GREEDY:
        PatternAnalyzer.MultiGroupGreedyInfo multiGroupInfo =
            (PatternAnalyzer.MultiGroupGreedyInfo) result.patternInfo;
        MultiGroupGreedyBytecodeGenerator multiGroupGen =
            new MultiGroupGreedyBytecodeGenerator(multiGroupInfo, nfa.getGroupCount());
        multiGroupGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateMatchFromPositionMethod(
            cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        multiGroupGen.generateTryMatchBoundsFromPositionMethod(
            cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case SPECIALIZED_CONCAT_GREEDY_GROUP:
        ConcatGreedyGroupInfo concatGreedyInfo = (ConcatGreedyGroupInfo) result.patternInfo;
        ConcatGreedyGroupBytecodeGenerator concatGreedyGen =
            new ConcatGreedyGroupBytecodeGenerator(
                concatGreedyInfo, "com.datadoghq.reggie.runtime." + className);
        concatGreedyGen.generate(cw);
        break;

      case SPECIALIZED_QUANTIFIED_GROUP:
        if (result.patternInfo instanceof QuantifiedGroupInfo) {
          QuantifiedGroupInfo quantifiedGroupInfo = (QuantifiedGroupInfo) result.patternInfo;
          QuantifiedGroupBytecodeGenerator quantifiedGroupGen =
              new QuantifiedGroupBytecodeGenerator(
                  quantifiedGroupInfo, "com.datadoghq.reggie.runtime." + className);
          quantifiedGroupGen.generate(cw);
        } else if (result.patternInfo instanceof ConcatQuantifiedGroupsInfo) {
          ConcatQuantifiedGroupsInfo concatGroupsInfo =
              (ConcatQuantifiedGroupsInfo) result.patternInfo;
          ConcatQuantifiedGroupsBytecodeGenerator concatGroupsGen =
              new ConcatQuantifiedGroupsBytecodeGenerator(
                  concatGroupsInfo, "com.datadoghq.reggie.runtime." + className);
          concatGroupsGen.generate(cw);
        }
        break;

      case SPECIALIZED_FIXED_SEQUENCE:
        PatternAnalyzer.FixedSequenceInfo fixedInfo =
            (PatternAnalyzer.FixedSequenceInfo) result.patternInfo;
        FixedSequenceBytecodeGenerator fixedGen =
            new FixedSequenceBytecodeGenerator(fixedInfo, nfa.getGroupCount());
        if (fixedGen.needsBoundaryHelpers()) {
          fixedGen.generateBoundaryHelperMethods(cw, "com/datadoghq/reggie/runtime/" + className);
        }
        fixedGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        fixedGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        fixedGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        fixedGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        fixedGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        fixedGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        fixedGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        fixedGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        fixedGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case SPECIALIZED_SUFFIX_SEQUENCE:
        PatternAnalyzer.SuffixSequenceInfo suffixInfo =
            (PatternAnalyzer.SuffixSequenceInfo) result.patternInfo;
        SuffixSequenceBytecodeGenerator suffixGen =
            new SuffixSequenceBytecodeGenerator(suffixInfo, nfa.getGroupCount());
        suffixGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        suffixGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        suffixGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        suffixGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        suffixGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        suffixGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        suffixGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        suffixGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        suffixGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case SPECIALIZED_BOUNDED_QUANTIFIERS:
        PatternAnalyzer.BoundedQuantifierInfo boundedInfo =
            (PatternAnalyzer.BoundedQuantifierInfo) result.patternInfo;
        BoundedQuantifierBytecodeGenerator boundedGen =
            new BoundedQuantifierBytecodeGenerator(boundedInfo, nfa.getGroupCount());
        boundedGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        boundedGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        boundedGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        boundedGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        boundedGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        boundedGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        boundedGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        boundedGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        boundedGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case ONEPASS_NFA:
        OnePassBytecodeGenerator onePass = new OnePassBytecodeGenerator(nfa);
        onePass.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        onePass.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        onePass.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        onePass.generateMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        onePass.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        onePass.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        onePass.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        onePass.generateMatchInRangeMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        onePass.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case DFA_UNROLLED:
      case DFA_UNROLLED_WITH_ASSERTIONS:
      case DFA_UNROLLED_WITH_GROUPS:
        DFAUnrolledBytecodeGenerator unrolled =
            new DFAUnrolledBytecodeGenerator(
                result.dfa, nfa.getGroupCount(), result.useTaggedDFA, nfa);
        unrolled.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        unrolled.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        unrolled.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        unrolled.generateMatchesAtStartMethod(cw); // Required by findFrom
        unrolled.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        // Private helper for match(): no priority-cut, used when scanPath would stop too early.
        if (result.useTaggedDFA && nfa.getGroupCount() > 0) {
          unrolled.generateFindMatchFromMethodTaggedNoCut(
              cw, "com/datadoghq/reggie/runtime/" + className);
        }
        unrolled.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        unrolled.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        unrolled.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        unrolled.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        unrolled.generateFindLongestMatchEndMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        unrolled.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        // Static lookup tables for range-heavy charsets (>= LOOKUP_TABLE_RANGE_THRESHOLD ranges,
        // e.g. \\p{IsAlphabetic}): replaces the inline cascade that could exceed the 64 KB
        // per-method limit. Emitted after every method that may reference a table. No-op when no
        // charset crossed the threshold.
        unrolled.generateLookupTables(cw);
        break;

      case DFA_SWITCH:
      case DFA_SWITCH_WITH_ASSERTIONS:
      case DFA_SWITCH_WITH_GROUPS:
        DFASwitchBytecodeGenerator switchGen =
            new DFASwitchBytecodeGenerator(result.dfa, nfa.getGroupCount(), nfa);
        switchGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateMatchesAtStartMethod(cw); // Required by findFrom
        switchGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        switchGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case DFA_TABLE:
        DFATableBytecodeGenerator tableGen = new DFATableBytecodeGenerator(result.dfa);
        tableGen.generateStaticData(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        tableGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case BITPARALLEL_GLUSHKOV:
        BitParallelGlushkovBytecodeGenerator glushkovGen =
            new BitParallelGlushkovBytecodeGenerator(GlushkovAutomaton.from(nfa));
        glushkovGen.generateStaticData(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        glushkovGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case COUNTING_GLUSHKOV:
        PatternAnalyzer.CountingGlushkovInfo cgInfo =
            (PatternAnalyzer.CountingGlushkovInfo) result.patternInfo;
        CountingGlushkovBytecodeGenerator cgGen =
            new CountingGlushkovBytecodeGenerator(
                cgInfo.base, cgInfo.counterMin, cgInfo.counterMax);
        cgGen.generateStaticData(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        cgGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case FIXED_REPETITION_BACKREF:
        FixedRepetitionBackrefInfo fixedRepBackrefInfo =
            (FixedRepetitionBackrefInfo) result.patternInfo;
        FixedRepetitionBackrefBytecodeGenerator fixedRepGen =
            new FixedRepetitionBackrefBytecodeGenerator(
                fixedRepBackrefInfo, "com/datadoghq/reggie/runtime/" + className);
        fixedRepGen.generateMatchesMethod(cw);
        fixedRepGen.generateFindMethod(cw);
        fixedRepGen.generateFindFromMethod(cw);
        fixedRepGen.generateMatchMethod(cw);
        fixedRepGen.generateFindMatchMethod(cw);
        fixedRepGen.generateFindMatchFromMethod(cw);
        fixedRepGen.generateMatchesBoundedMethod(cw);
        fixedRepGen.generateMatchBoundedMethod(cw);
        break;

      case PINNED_BACKREFERENCE:
        PinnedBackreferenceInfo pinnedBackrefInfo = (PinnedBackreferenceInfo) result.patternInfo;
        PinnedBackreferenceBytecodeGenerator pinnedBackrefGen =
            new PinnedBackreferenceBytecodeGenerator(
                pinnedBackrefInfo, "com/datadoghq/reggie/runtime/" + className);
        pinnedBackrefGen.generateMatchesMethod(cw);
        pinnedBackrefGen.generateFindMethod(cw);
        pinnedBackrefGen.generateFindFromMethod(cw);
        pinnedBackrefGen.generateMatchMethod(cw);
        pinnedBackrefGen.generateFindMatchMethod(cw);
        pinnedBackrefGen.generateFindMatchFromMethod(cw);
        pinnedBackrefGen.generateMatchesBoundedMethod(cw);
        break;

      case SPECIALIZED_OPTIONAL_GROUP:
        SpecializedOptionalGroupInfo specOptGroupInfo =
            (SpecializedOptionalGroupInfo) result.patternInfo;
        SpecializedOptionalGroupBytecodeGenerator specOptGroupGen =
            new SpecializedOptionalGroupBytecodeGenerator(
                specOptGroupInfo, "com/datadoghq/reggie/runtime/" + className);
        specOptGroupGen.generateMatchesMethod(cw);
        specOptGroupGen.generateFindMethod(cw);
        specOptGroupGen.generateFindFromMethod(cw);
        specOptGroupGen.generateMatchMethod(cw);
        specOptGroupGen.generateFindMatchMethod(cw);
        specOptGroupGen.generateFindMatchFromMethod(cw);
        break;

      case VARIABLE_CAPTURE_BACKREF:
        VariableCaptureBackrefInfo varCaptureBackrefInfo =
            (VariableCaptureBackrefInfo) result.patternInfo;
        VariableCaptureBackrefBytecodeGenerator varCaptureGen =
            new VariableCaptureBackrefBytecodeGenerator(
                varCaptureBackrefInfo, "com/datadoghq/reggie/runtime/" + className);
        varCaptureGen.generate(cw);
        break;

      case OPTIONAL_GROUP_BACKREF:
        OptionalGroupBackrefInfo optGroupBackrefInfo =
            (OptionalGroupBackrefInfo) result.patternInfo;
        OptionalGroupBackrefBytecodeGenerator optGroupGen =
            new OptionalGroupBackrefBytecodeGenerator(
                optGroupBackrefInfo, "com/datadoghq/reggie/runtime/" + className);
        optGroupGen.generate(cw);
        break;

      case LINEAR_BACKREFERENCE:
        LinearPatternInfo linearInfo = (LinearPatternInfo) result.patternInfo;
        LinearPatternBytecodeGenerator linearGen =
            new LinearPatternBytecodeGenerator(linearInfo, caseInsensitive);
        linearGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        linearGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        linearGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        linearGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        linearGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        linearGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        linearGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        linearGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        linearGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case SPECIALIZED_BACKREFERENCE:
        BackreferencePatternInfo backrefInfo = (BackreferencePatternInfo) result.patternInfo;
        BackreferenceBytecodeGenerator backrefGen = new BackreferenceBytecodeGenerator(backrefInfo);
        backrefGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        backrefGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        backrefGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        backrefGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        backrefGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        backrefGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        backrefGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        backrefGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case SPECIALIZED_LITERAL_LOOKAHEADS: // Optimize lookaheads with extractable literals using
        // indexOf()
        com.datadoghq.reggie.codegen.analysis.LiteralLookaheadPatternInfo literalInfo =
            (com.datadoghq.reggie.codegen.analysis.LiteralLookaheadPatternInfo) result.patternInfo;
        NFABytecodeGenerator literalGen =
            new NFABytecodeGenerator(
                nfa,
                null,
                literalInfo,
                result.requiredLiterals,
                result.lookaheadGreedyInfo,
                result.usePosixLastMatch,
                caseInsensitive);
        literalGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateFindLongestMatchEndMethod(
            cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        literalGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case HYBRID_DFA_LOOKAHEAD:
      case SPECIALIZED_MULTIPLE_LOOKAHEADS: // Tier 3: Same as HYBRID but with 2+ lookaheads
        // Hybrid strategy: use DFA for lookahead sub-patterns, NFA for main pattern
        PatternAnalyzer.HybridDFALookaheadInfo hybridInfo =
            (PatternAnalyzer.HybridDFALookaheadInfo) result.patternInfo;
        NFABytecodeGenerator hybridGen =
            new NFABytecodeGenerator(
                nfa,
                hybridInfo,
                null,
                result.requiredLiterals,
                result.lookaheadGreedyInfo,
                result.usePosixLastMatch,
                caseInsensitive);
        hybridGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        hybridGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        hybridGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        hybridGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        hybridGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        hybridGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        hybridGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        hybridGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        // No generateFindLongestMatchEndMethod: hybrid NFAs always carry lookaround assertions,
        // and the shared findBoundsFrom routes assertion-bearing NFAs to findMatchFrom, so the
        // helper would be unreferenced dead bytecode.
        hybridGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      case OPTIMIZED_NFA_WITH_BACKREFS:
        {
          NFABytecodeGenerator nfaGen =
              new NFABytecodeGenerator(
                  nfa,
                  null,
                  null,
                  result.requiredLiterals,
                  result.lookaheadGreedyInfo,
                  result.usePosixLastMatch,
                  caseInsensitive,
                  true);
          nfaGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateMatchBoundedMethod(
              cw, "com/datadoghq/reggie/runtime/" + className); // Phase 1.1 optimization
          nfaGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateMatchBoundedCharSequenceMethod(
              cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          // Do not override findBoundsFrom: the base-class default delegates to findMatchFrom,
          // which preserves backref group semantics. findLongestMatchEnd runs without group
          // tracking and would skip backrefCheck states, producing incorrect bounds.
          break;
        }
      case LAZY_DFA:
        {
          LazyDFABytecodeGenerator lazyGen = new LazyDFABytecodeGenerator(nfa);
          lazyGen.generateStaticFields(cw, "com/datadoghq/reggie/runtime/" + className);
          lazyGen.generateNfaStepMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          // apply() satisfies NfaStep; matches/match/matchesBounded/matchBounded are compact.
          lazyGen.generateApplyMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          lazyGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          lazyGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          lazyGen.generateMatchesBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          lazyGen.generateMatchBoundedMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          // find/findFrom use the DFA cache for O(n) scanning; match-span methods that need
          // the exact match end still delegate to the NFA for findLongestMatchEnd.
          NFABytecodeGenerator nfaDelegate =
              new NFABytecodeGenerator(
                  nfa,
                  null,
                  null,
                  result.requiredLiterals,
                  result.lookaheadGreedyInfo,
                  result.usePosixLastMatch,
                  caseInsensitive);
          // String overload of matchBounded called internally by findMatchFrom/findMatch.
          // Uses a compact stub (no NFA bytecode) to avoid the 64 KB method size limit.
          lazyGen.generateMatchBoundedStringMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          lazyGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          lazyGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaDelegate.generateFindLongestMatchEndMethod(
              cw, "com/datadoghq/reggie/runtime/" + className);
          nfaDelegate.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaDelegate.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaDelegate.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          break;
        }

      case OPTIMIZED_NFA:
      case OPTIMIZED_NFA_WITH_LOOKAROUND:
        {
          NFABytecodeGenerator nfaGen =
              new NFABytecodeGenerator(
                  nfa,
                  null,
                  null,
                  result.requiredLiterals,
                  result.lookaheadGreedyInfo,
                  result.usePosixLastMatch,
                  caseInsensitive);
          nfaGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateMatchBoundedMethod(
              cw, "com/datadoghq/reggie/runtime/" + className); // Phase 1.1 optimization
          nfaGen.generateFindLongestMatchEndMethod(
              cw, "com/datadoghq/reggie/runtime/" + className); // Helper for greedy optimization
          nfaGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          nfaGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
          break;
        }

      case RECURSIVE_DESCENT:
        // Context-free patterns: subroutines, conditionals, branch reset
        // Requires specialized recursive descent parser
        RecursiveDescentBytecodeGenerator recursiveGen =
            new RecursiveDescentBytecodeGenerator(ast, nfa, rdOneWay);

        // IMPORTANT: Generate parser methods FIRST (parseRoot and AST parsers)
        // The public API methods depend on these parser methods being present
        // S: Backend choice - ASM (mandatory for Java 21)
        // S: Idempotence strategy - N/A (generates fresh class each time)
        // S: Stack annotations - Added throughout RecursiveDescentBytecodeGenerator
        recursiveGen.generateAllParserMethods(cw, "com/datadoghq/reggie/runtime/" + className);

        // Now generate public API methods (these call the parser methods)
        recursiveGen.generateMatchesMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        recursiveGen.generateMatchIntoMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        recursiveGen.generateFindMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        recursiveGen.generateFindFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        recursiveGen.generateFindBoundsFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        recursiveGen.generateMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        recursiveGen.generateFindMatchMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        recursiveGen.generateFindMatchFromMethod(cw, "com/datadoghq/reggie/runtime/" + className);
        break;

      default:
        throw new IllegalStateException("Unknown strategy: " + result.strategy);
    }

    cw.visitEnd();
    byte[] bytecode = cw.toByteArray();

    // Record the actual routing decision for debug tooling (see describeRouting).
    noteRouting(result.strategy.name());

    // Debug: Trace bytecode if system property is set
    String tracePattern = System.getProperty("reggie.debug.trace");
    if (tracePattern != null && pattern.equals(tracePattern)) {
      System.out.println("=== BYTECODE TRACE FOR PATTERN: " + pattern + " ===");
      System.out.println("Strategy: " + result.strategy);
      ClassReader cr = new ClassReader(bytecode);
      TraceClassVisitor tcv = new TraceClassVisitor(new PrintWriter(System.out, true));
      cr.accept(tcv, 0);
      System.out.println("=== END BYTECODE TRACE ===");
    }

    // Debug: Write bytecode to file if system property is set
    String debugDir = System.getProperty("reggie.debug.bytecode");
    if (debugDir != null) {
      try {
        java.nio.file.Path dir = java.nio.file.Paths.get(debugDir);
        java.nio.file.Files.createDirectories(dir);
        String debugFileName =
            "Matcher_" + pattern.replaceAll("[^a-zA-Z0-9]", "_") + "_" + result.strategy + ".class";
        java.nio.file.Path classFile = dir.resolve(debugFileName);
        java.nio.file.Files.write(classFile, bytecode);
        System.out.println("DEBUG: Wrote bytecode to " + classFile);
      } catch (Exception ex) {
        System.err.println("DEBUG: Failed to write bytecode: " + ex.getMessage());
      }
    }

    return bytecode;
  }

  /**
   * Generate constructor that accepts pattern string and calls super(pattern). This allows the same
   * class to be reused with different patterns (structural caching).
   */
  private static void generateConstructor(
      ClassWriter cw,
      String pattern,
      String className,
      boolean needsNFAState,
      boolean needsRecursiveDescent,
      NFA nfa,
      RegexNode ast) {
    // Generate constructor with String parameter: (Ljava/lang/String;)V
    MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "(Ljava/lang/String;)V", null, null);
    mv.visitCode();

    // Load 'this'
    mv.visitVarInsn(ALOAD, 0);

    // Load pattern string parameter (from constructor argument)
    mv.visitVarInsn(ALOAD, 1);

    // Call super(pattern)
    mv.visitMethodInsn(
        INVOKESPECIAL,
        "com/datadoghq/reggie/runtime/ReggieMatcher",
        "<init>",
        "(Ljava/lang/String;)V",
        false);

    // Initialize NFA state for NFA-based strategies
    if (needsNFAState) {
      mv.visitVarInsn(ALOAD, 0); // this
      mv.visitLdcInsn(nfa.getStates().size()); // stateCount
      mv.visitLdcInsn(nfa.getGroupCount()); // groupCount
      mv.visitMethodInsn(
          INVOKEVIRTUAL,
          "com/datadoghq/reggie/runtime/ReggieMatcher",
          "initNFAState",
          "(II)V",
          false);
    }

    if (needsRecursiveDescent) {
      mv.visitVarInsn(ALOAD, 0); // this
      mv.visitLdcInsn(
          nfa != null ? nfa.getGroupCount() : GroupCounter.count(pattern)); // groupCount
      mv.visitMethodInsn(
          INVOKEVIRTUAL,
          "com/datadoghq/reggie/runtime/ReggieMatcher",
          "initRecursiveState",
          "(I)V",
          false);
    }

    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  /**
   * Count capturing groups in pattern (simple heuristic). This is a simplified implementation -
   * proper counting happens in parser.
   */
  /**
   * Check if pattern has global case-insensitive mode (?i). Returns true if pattern starts with
   * (?i) or has (?i) at the beginning.
   */
  private static boolean isCaseInsensitive(String pattern) {
    if (pattern == null || pattern.length() < 4) {
      return false;
    }
    // Check for (?i) at start or after initial anchors
    int startIdx = 0;
    if (pattern.charAt(0) == '^') {
      startIdx = 1;
    }
    if (startIdx + 3 < pattern.length()
        && pattern.charAt(startIdx) == '('
        && pattern.charAt(startIdx + 1) == '?'
        && pattern.charAt(startIdx + 2) == 'i'
        && pattern.charAt(startIdx + 3) == ')') {
      return true;
    }
    return false;
  }
}
