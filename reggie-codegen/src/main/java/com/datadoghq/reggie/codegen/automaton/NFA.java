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
package com.datadoghq.reggie.codegen.automaton;

import java.util.*;

/**
 * Non-deterministic Finite Automaton with epsilon transitions. Used as intermediate representation
 * for regex patterns.
 */
public final class NFA {

  private final List<NFAState> states;
  private final NFAState startState;
  private final Set<NFAState> acceptStates;
  private final int groupCount;
  private final boolean hasCountedLoops;
  private final boolean hasPinnedGroups;
  private final boolean hasGrapheme;

  public NFA(
      List<NFAState> states, NFAState startState, Set<NFAState> acceptStates, int groupCount) {
    this.states = List.copyOf(states);
    this.startState = startState;
    this.acceptStates = Set.copyOf(acceptStates);
    this.groupCount = groupCount;
    boolean counted = false;
    boolean pinned = false;
    boolean grapheme = false;
    for (NFAState s : this.states) {
      counted |= s.countedLoopId != null;
      pinned |= s.pinGroup != null || s.countedLoopPinGroup >= 0;
      grapheme |= s.grapheme;
    }
    this.hasCountedLoops = counted;
    this.hasPinnedGroups = pinned;
    this.hasGrapheme = grapheme;
  }

  public List<NFAState> getStates() {
    return states;
  }

  public NFAState getStartState() {
    return startState;
  }

  public Set<NFAState> getAcceptStates() {
    return acceptStates;
  }

  public int getGroupCount() {
    return groupCount;
  }

  /**
   * True if any state is a counted-loop re-entry marker (bounded-quantifier loop lowering). Such
   * NFAs must only be executed by the counter-aware backtracking matcher; every other engine would
   * misread the loops as unbounded (x* instead of x{min,max}).
   */
  public boolean hasCountedLoops() {
    return hasCountedLoops;
  }

  /**
   * True if any state carries a {@link NFAState#pinGroup} or {@link NFAState#countedLoopPinGroup}
   * marker. Only PikeVM and BackrefBacktrackMatcher honor the markers; every other capture engine
   * reports the plain last-iteration span for such groups.
   */
  public boolean hasPinnedGroups() {
    return hasPinnedGroups;
  }

  /**
   * True if any state matches an extended grapheme cluster ({@code \X}). Only the runtime
   * backtracking matcher executes grapheme states.
   */
  public boolean hasGrapheme() {
    return hasGrapheme;
  }

  /**
   * Check if this NFA contains a multiline start anchor (^ in multiline mode).
   *
   * @return true if any state has START_MULTILINE anchor
   */
  public boolean hasMultilineStartAnchor() {
    for (NFAState state : states) {
      if (state.anchor == AnchorType.START_MULTILINE) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if this NFA contains a multiline end anchor ($ in multiline mode).
   *
   * @return true if any state has END_MULTILINE anchor
   */
  public boolean hasMultilineEndAnchor() {
    for (NFAState state : states) {
      if (state.anchor == AnchorType.END_MULTILINE) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if this NFA contains a non-multiline start anchor (^). For string anchor \A, use
   * hasStringStartAnchor().
   *
   * @return true if any state has START anchor
   */
  public boolean hasStartAnchor() {
    for (NFAState state : states) {
      if (state.anchor == AnchorType.START) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if this NFA contains a non-multiline end anchor ($). For string anchors \Z and \z, use
   * hasStringEndAnchor() and hasStringEndAbsoluteAnchor().
   *
   * @return true if any state has END anchor
   */
  public boolean hasEndAnchor() {
    for (NFAState state : states) {
      if (state.anchor == AnchorType.END) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if this NFA contains a STRING_END anchor (\Z). \Z matches at end of string or before
   * final newline.
   */
  public boolean hasStringEndAnchor() {
    for (NFAState state : states) {
      if (state.anchor == AnchorType.STRING_END) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if this NFA contains a STRING_END_ABSOLUTE anchor (\z). \z matches only at absolute end
   * of string.
   */
  public boolean hasStringEndAbsoluteAnchor() {
    for (NFAState state : states) {
      if (state.anchor == AnchorType.STRING_END_ABSOLUTE) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if this NFA contains a STRING_START anchor (\A). \A matches only at start of string, not
   * affected by multiline.
   */
  public boolean hasStringStartAnchor() {
    for (NFAState state : states) {
      if (state.anchor == AnchorType.STRING_START) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if this NFA contains a word-boundary anchor ({@code \b} or {@code \B}).
   *
   * @return true if any state has WORD_BOUNDARY or NON_WORD_BOUNDARY anchor
   */
  public boolean hasWordBoundaryAnchor() {
    for (NFAState state : states) {
      if (state.anchor == AnchorType.WORD_BOUNDARY
          || state.anchor == AnchorType.NON_WORD_BOUNDARY) {
        return true;
      }
    }
    return false;
  }

  /**
   * Check if a start anchor is REQUIRED to match this pattern. Unlike hasStartAnchor(), this
   * returns true only if ALL paths to character transitions go through a START or STRING_START
   * anchor.
   *
   * <p>For example: - "^foo" requires start anchor (returns true) - "(^foo|bar)" does NOT require
   * start anchor (returns false) - "bar" branch can match anywhere - "foo" does NOT require start
   * anchor (returns false)
   *
   * <p>This is used to optimize find() operations - we can skip non-zero positions only when
   * requiresStartAnchor() returns true.
   */
  public boolean requiresStartAnchor() {
    return requiresAnchorOnAllPaths(AnchorType.START, AnchorType.STRING_START);
  }

  /**
   * Check if a multiline start anchor is REQUIRED to match this pattern. Returns true only if ALL
   * paths to character transitions go through a {@code START_MULTILINE}, {@code START}, or {@code
   * STRING_START} anchor. {@code START} and {@code STRING_START} are treated as sufficient barriers
   * because a pattern anchored at the absolute start of input is trivially also anchored at a line
   * start, so the same find()-position optimization applies.
   *
   * <p>This is used to optimize find() operations - we can skip positions not following '\n' only
   * when all paths require the multiline anchor.
   */
  public boolean requiresMultilineStartAnchor() {
    boolean hasMultilineAnchor =
        states.stream().anyMatch(s -> s.anchor == AnchorType.START_MULTILINE);
    if (!hasMultilineAnchor) {
      return false;
    }
    return requiresAnchorOnAllPaths(
        AnchorType.START_MULTILINE, AnchorType.START, AnchorType.STRING_START);
  }

  private boolean requiresAnchorOnAllPaths(AnchorType... barriers) {
    Set<AnchorType> barrierSet = EnumSet.copyOf(Arrays.asList(barriers));
    Set<NFAState> visited = new HashSet<>();
    Queue<NFAState> queue = new ArrayDeque<>();
    queue.add(startState);
    visited.add(startState);
    while (!queue.isEmpty()) {
      NFAState state = queue.poll();
      if (barrierSet.contains(state.anchor)) {
        continue;
      }
      if (!state.getTransitions().isEmpty()) {
        return false;
      }
      // If accept is reachable without crossing the barrier (e.g. via END anchor for bare `$`),
      // the pattern can match at positions other than the start, so the find()-loop "only try
      // tryPos == 0" optimization is unsound.
      if (acceptStates.contains(state)) {
        return false;
      }
      for (NFAState next : state.getEpsilonTransitions()) {
        if (visited.add(next)) {
          queue.add(next);
        }
      }
    }
    return true;
  }

  /**
   * Check if this NFA has a backreference that references a group captured inside a lookahead. This
   * is important for indexOf optimization - patterns like (?=(\w+))\1: need to try positions before
   * where the required literal appears, because the lookahead capture happens at that earlier
   * position.
   */
  public boolean hasBackrefToLookaheadCapture() {
    // First, collect all groups that are captured inside lookaheads
    Set<Integer> groupsInLookaheads = new HashSet<>();
    for (NFAState state : states) {
      if (state.assertionType == AssertionType.POSITIVE_LOOKAHEAD
          || state.assertionType == AssertionType.NEGATIVE_LOOKAHEAD) {
        // Traverse the assertion sub-pattern to find captured groups
        collectGroupsInAssertion(
            state.assertionStartState, state.assertionAcceptStates, groupsInLookaheads);
      }
    }

    if (groupsInLookaheads.isEmpty()) {
      return false;
    }

    // Now check if any backref references these groups
    for (NFAState state : states) {
      if (state.backrefCheck != null && groupsInLookaheads.contains(state.backrefCheck)) {
        return true;
      }
    }

    return false;
  }

  /** Helper to collect group numbers captured inside an assertion sub-pattern. */
  private void collectGroupsInAssertion(
      NFAState startState, Set<NFAState> acceptStates, Set<Integer> groups) {
    if (startState == null) return;

    Set<NFAState> visited = new HashSet<>();
    Queue<NFAState> queue = new LinkedList<>();
    queue.add(startState);
    visited.add(startState);

    while (!queue.isEmpty()) {
      NFAState state = queue.poll();

      // Check for group captures
      if (state.enterGroup != null) {
        groups.add(state.enterGroup);
      }

      // Follow transitions within the assertion sub-pattern
      for (Transition t : state.getTransitions()) {
        if (!visited.contains(t.target)) {
          visited.add(t.target);
          queue.add(t.target);
        }
      }

      // Follow epsilon transitions
      for (NFAState next : state.getEpsilonTransitions()) {
        if (!visited.contains(next)) {
          visited.add(next);
          queue.add(next);
        }
      }
    }
  }

  /**
   * Compute a content-based hash code that includes character sets. Critical for distinguishing
   * patterns with different case-sensitivity (e.g., "(ab)c" vs "(a(?i)b)c").
   */
  public long contentHashCode() {
    // 64-bit: this is the sole structural discriminator for NFA-only strategies (e.g.
    // OPTIMIZED_NFA_WITH_BACKREFS, where StructuralHash has no DFA topology to mix in). A 32-bit
    // value gave a ~7% birthday-collision rate at ~25k patterns, producing structural-cache
    // false-hits (one pattern reusing another's generated class) — i.e. wrong match results.
    return contentHashCode(31L);
  }

  /**
   * Second, independent content hash (different polynomial multiplier) used by {@code
   * StructuralHash.computeVerification} for verify-on-hit: two structurally-distinct NFAs that
   * collide under {@link #contentHashCode()} are extremely unlikely to also collide here, so the
   * cache can detect a false-hit and regenerate rather than return a wrong matcher.
   */
  public long contentHashCodeAlt() {
    return contentHashCode(1099511628211L); // FNV-1a 64-bit prime
  }

  private long contentHashCode(long mult) {
    long hash = 1L;
    hash = mult * hash + states.size();

    for (NFAState state : states) {
      // Anchor each state's local features to its own (deterministic, construction-order) id, and
      // include transition/epsilon TARGET ids below, so the hash captures graph TOPOLOGY (who
      // connects to whom) — not just a per-state feature multiset. Without target connectivity two
      // differently-wired NFAs with identical local features collided to the same hash.
      hash = mult * hash + state.id;

      // Include transition count
      hash = mult * hash + state.getTransitions().size();

      // Include character set content AND target for each transition
      for (Transition t : state.getTransitions()) {
        hash = mult * hash + t.chars.hashCode();
        hash = mult * hash + t.target.id;
      }

      // Include epsilon transition targets in order (count is implied)
      hash = mult * hash + state.getEpsilonTransitions().size();
      for (NFAState eps : state.getEpsilonTransitions()) {
        hash = mult * hash + eps.id;
      }

      // Include group markers
      hash = mult * hash + (state.enterGroup != null ? state.enterGroup + 1 : 0);
      hash = mult * hash + (state.exitGroup != null ? state.exitGroup + 1 : 0);
      hash = mult * hash + (state.pinGroup != null ? state.pinGroup + 1 : 0);

      // Assertion type: use ordinal() — hashCode() uses System.identityHashCode() which can be 0.
      hash = mult * hash + (state.assertionType != null ? state.assertionType.ordinal() + 1 : 0);

      // Anchor type: states with different anchors (END vs STRING_END_ABSOLUTE vs null)
      // generate different bytecode; omitting this caused structural-cache collisions.
      hash = mult * hash + (state.anchor != null ? state.anchor.ordinal() + 1 : 0);

      // Backref group: patterns differing only in referenced group number must not share
      // a structural-cache entry (e.g. (a)(b)\1 vs (a)(b)\2).
      hash = mult * hash + (state.backrefCheck != null ? state.backrefCheck + 1 : 0);

      // Extended grapheme cluster marker (\X).
      hash = mult * hash + (state.grapheme ? 1 : 0);

      // Lookbehind width: patterns with different fixed-width lookbehind windows generate
      // different bytecode (the width is pushed as a literal constant in the assertion check).
      // assertionWidth == -1 for non-lookbehind states, so add 1 to distinguish from unset.
      hash = mult * hash + (state.assertionWidth + 1);

      hash = mult * hash + state.atomicEntry + 1; // +1 distinguishes id=0 from absent (-1)
      hash = mult * hash + state.atomicExit + 1;
    }

    return hash;
  }

  /** Number of distinct atomic group ids in this NFA (max id + 1, or 0 if none). */
  public int getAtomicGroupCount() {
    int max = -1;
    for (NFAState state : states) {
      if (state.atomicEntry >= 0) max = Math.max(max, state.atomicEntry);
      if (state.atomicExit >= 0) max = Math.max(max, state.atomicExit);
    }
    return max + 1;
  }

  /** NFA state with character transitions and epsilon transitions. */
  public static final class NFAState {
    public final int id;
    private final List<Transition> transitions = new ArrayList<>();
    private final List<NFAState> epsilonTransitions = new ArrayList<>();

    // For capturing groups
    public Integer enterGroup = null; // entering group N
    public Integer exitGroup = null; // exiting group N

    // JDK GroupCurly span pin: epsilon forwarder on the exit of a greedy (X){min,max} taken after
    // more than min iterations, inside an outer repeat. java.util.regex rewrites group N to the
    // last iteration of the earliest such exit on the match path, overriding later iterations;
    // the first pin on a thread's path therefore fixes the reported span of group N.
    public Integer pinGroup = null;

    // For atomic groups: atomicEntry >= 0 on the entry state of atomic group N;
    // atomicExit >= 0 on the exit state of atomic group N (same N pairs entry/exit).
    public int atomicEntry = -1;
    public int atomicExit = -1;

    // For backreferences
    public Integer backrefCheck = null; // check backreference N

    // For extended grapheme cluster (\X): atomically consumes one cluster via GraphemeScanner.
    public boolean grapheme = false;

    // For anchors
    public AnchorType anchor = null;

    // For assertions (lookahead/lookbehind)
    public AssertionType assertionType = null;
    public NFAState assertionStartState = null; // Sub-pattern start
    public Set<NFAState> assertionAcceptStates = null; // Sub-pattern accepts
    public int assertionWidth = -1; // For lookbehind

    // For conditional patterns (?(n)then|else)
    public Integer conditionalGroup = null; // Group number to check
    public NFAState thenBranch = null; // Entry if group matched
    public NFAState elseBranch = null; // Entry if group didn't match (may be null)

    // Subroutine call (?n) / (?R) / (?&name), built only by the call-state builder
    // (ThompsonBuilder(lazyAware, true)): callTarget is the called group number (0 = whole
    // pattern), callEntry the entry of the called group's body (whole pattern: the start state)
    // and callReturns the states that end the call (the group's exit states; whole pattern: the
    // accept states). The state's epsilon transitions are the continuation after the call.
    public int callTarget = -1;
    public NFAState callEntry = null;
    public Set<NFAState> callReturns = null;

    // Counted-loop re-entry marker: when countedLoopId != null, this
    // state is the decision point of a bounded-quantifier loop x{min,max} whose unrolled size
    // exceeded the builder budget. It has NO outgoing epsilon transitions — the two branches are
    // encoded as explicit target ids and interpreted by the counter-aware backtracking matcher:
    //   - iterate: go to countedLoopBodyEntryId, permitted while count < countedLoopTailMax
    //     (tail count; max - min — min copies are unrolled before the marker), incrementing it;
    //   - stop: go to countedLoopStopId (the quantifier fragment's exit), always permitted
    //     (reaching the marker means at least min body passes have completed).
    // Priority between the branches: greedy prefers iterate, lazy prefers stop (countedLoopLazy).
    // Every non-backtracking consumer (DFA/BitState/PikeVM/NFA codegen/analysis passes) must
    // refuse NFAs containing these markers — see NFA#hasCountedLoops().
    public Integer countedLoopId = null;
    public int countedLoopTailMax = -1;
    public boolean countedLoopLazy = false;
    public int countedLoopBodyEntryId = -1;
    public int countedLoopStopId = -1;
    // Group pinned (see pinGroup) when the stop branch is taken after at least one tail pass, i.e.
    // after more than min iterations; -1 = none.
    public int countedLoopPinGroup = -1;

    public NFAState(int id) {
      this.id = id;
    }

    public void addTransition(CharSet chars, NFAState target) {
      transitions.add(new Transition(chars, target));
    }

    public void addEpsilonTransition(NFAState target) {
      epsilonTransitions.add(target);
    }

    public List<Transition> getTransitions() {
      return Collections.unmodifiableList(transitions);
    }

    /**
     * Returns epsilon transitions in Perl thread priority order: first in list = highest priority.
     * This ordering is load-bearing: it encodes left-first alternation and greedy-match-first
     * quantifier semantics. The insertion order set by ThompsonBuilder MUST NOT be changed without
     * updating SubsetConstructor.orderedEpsilonClosure accordingly.
     */
    public List<NFAState> getEpsilonTransitions() {
      return Collections.unmodifiableList(epsilonTransitions);
    }

    @Override
    public String toString() {
      StringBuilder sb = new StringBuilder("State(" + id);
      if (enterGroup != null) sb.append(", enter=").append(enterGroup);
      if (exitGroup != null) sb.append(", exit=").append(exitGroup);
      if (pinGroup != null) sb.append(", pin=").append(pinGroup);
      if (backrefCheck != null) sb.append(", backref=").append(backrefCheck);
      if (anchor != null) sb.append(", anchor=").append(anchor);
      if (assertionType != null) sb.append(", assertion=").append(assertionType);
      sb.append(")");
      return sb.toString();
    }
  }

  /** Character transition from one state to another. */
  public static final class Transition {
    public final CharSet chars;
    public final NFAState target;

    public Transition(CharSet chars, NFAState target) {
      this.chars = chars;
      this.target = target;
    }

    @Override
    public String toString() {
      return chars + " -> " + target.id;
    }
  }

  /** Anchor types for position matching. */
  public enum AnchorType {
    START, // ^ (non-multiline)
    END, // $ (non-multiline)
    START_MULTILINE, // ^ (multiline mode - matches at start or after \n)
    END_MULTILINE, // $ (multiline mode - matches at end or before \n)
    WORD_BOUNDARY, // \b
    NON_WORD_BOUNDARY, // \B
    STRING_START, // \A (start of string, not affected by multiline)
    STRING_END, // \Z (end of string or before final newline)
    STRING_END_ABSOLUTE, // \z (absolute end of string)
    RESET_MATCH // \K (reset match start - always succeeds, resets group 0 start)
  }

  /** Assertion types for lookahead/lookbehind. */
  public enum AssertionType {
    POSITIVE_LOOKAHEAD, // (?=...)  - must match ahead
    NEGATIVE_LOOKAHEAD, // (?!...)  - must not match ahead
    POSITIVE_LOOKBEHIND, // (?<=...) - must match behind
    NEGATIVE_LOOKBEHIND // (?<!...) - must not match behind
  }

  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder("NFA(");
    sb.append("states=").append(states.size());
    sb.append(", start=").append(startState.id);
    sb.append(", accept=").append(acceptStates.stream().map(s -> s.id).toList());
    sb.append(", groups=").append(groupCount);
    sb.append(")");
    return sb.toString();
  }
}
