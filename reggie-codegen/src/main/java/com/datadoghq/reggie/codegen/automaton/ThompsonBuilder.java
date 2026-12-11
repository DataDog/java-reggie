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

import com.datadoghq.reggie.codegen.ast.*;
import java.util.*;

/**
 * Builds NFA from regex AST using Thompson's construction algorithm. Each regex construct is
 * converted to an NFA fragment with entry and exit states.
 */
public class ThompsonBuilder implements RegexVisitor<ThompsonBuilder.NFAFragment> {

  private int nextStateId = 0;
  private final List<NFA.NFAState> allStates = new ArrayList<>();

  /**
   * Hard cap on NFA state count for a single pattern. Nested bounded quantifiers multiply their
   * unrolled copies exponentially in {@link #buildCountedQuantifier} (e.g. 20 nested {0,8} groups
   * would request 8^20 states); this cap converts that into a graceful {@code
   * UnsupportedPatternException} instead of an OutOfMemoryError that could take down the host JVM.
   * Calibrated above the largest legitimate pattern observed in consumer repositories (the
   * ~300-char semver pattern with {0,256} bounded quantifiers builds ~0.3-0.6M states). Override
   * via -Dreggie.nfa.maxStates.
   */
  private static final int MAX_NFA_STATES = Integer.getInteger("reggie.nfa.maxStates", 1_000_000);

  /**
   * Budget, in NFA states, that a single bounded quantifier's unrolled tail may occupy before it is
   * lowered to a counted loop (see {@link #buildCountedLoopFragment}). Calibrated so ordinary
   * quantifiers keep the exact unrolled representation — and thus every existing strategy
   * (DFA/BitState/PikeVM/codegen) stays eligible — while monsters like the nested {0,256} semver
   * family (which unrolls to ~568k states, costs 2.3s to compile and ~100x-JDK matching) lower to
   * one body copy plus a counter marker. 5000 states is far above any single legitimate tail (e.g.
   * \d{0,256} unrolls to ~750) and far below the nested blowup threshold.
   */
  private static final int COUNTED_LOOP_UNROLL_BUDGET = 5_000;

  private int nextCountedLoopId = 0;

  private int nextAtomicId = 0;
  private final boolean lazyAware;

  /**
   * Build subroutine calls as call states ({@link NFA.NFAState#callTarget}) instead of throwing.
   * Only BackrefBacktrackMatcher executes call states.
   */
  private final boolean callStates;

  /** Call states and their AST nodes, resolved to targets at the end of {@link #build}. */
  private final List<NFA.NFAState> calls = new ArrayList<>();

  private final List<SubroutineNode> callNodes = new ArrayList<>();

  /** Every built instance of each capturing group (call-state builds only). */
  private final Map<GroupNode, List<NFAFragment>> groupInstances = new IdentityHashMap<>();

  /**
   * Number of enclosing quantifiers that can repeat (max &gt; 1), outside lookaround bodies, atomic
   * groups and possessive repeats.
   */
  private int repeatDepth = 0;

  /**
   * Quantifier wrapped directly in an atomic group: the parser's form of a possessive quantifier,
   * which java.util.regex does not compile to GroupCurly.
   */
  private RegexNode atomicBody;

  public ThompsonBuilder() {
    this(false, false);
  }

  public ThompsonBuilder(boolean lazyAware) {
    this(lazyAware, false);
  }

  public ThompsonBuilder(boolean lazyAware, boolean callStates) {
    this.lazyAware = lazyAware;
    this.callStates = callStates;
  }

  /**
   * Temporary structure during NFA construction. Represents a partial NFA with entry state and
   * multiple exit states.
   */
  public static class NFAFragment {
    public final NFA.NFAState entry;
    public final Set<NFA.NFAState> exits;

    public NFAFragment(NFA.NFAState entry, Set<NFA.NFAState> exits) {
      this.entry = entry;
      this.exits = exits;
    }

    public NFAFragment(NFA.NFAState entry, NFA.NFAState exit) {
      this.entry = entry;
      this.exits = Set.of(exit);
    }
  }

  public NFA build(RegexNode ast, int groupCount) {
    NFAFragment fragment = ast.accept(this);

    // Create final accept state
    NFA.NFAState acceptState = createState();

    // Connect all exits to accept state via epsilon
    for (NFA.NFAState exit : fragment.exits) {
      exit.addEpsilonTransition(acceptState);
    }

    if (!calls.isEmpty()) {
      resolveCalls(ast, fragment.entry, acceptState);
    }
    return new NFA(allStates, fragment.entry, Set.of(acceptState), groupCount);
  }

  /**
   * Sets each call state's target, entry and return states. The target is the first capturing group
   * in pattern order with the call's number, or with the named group's number when the call is
   * named; the call runs its instance reachable from the start with the lowest entry id (a
   * quantifier builds one instance per copy). A target with no such instance ({@code
   * (?:(a)){0}(?1)}, or a group inside a lookaround) gets one call-only instance, built here and
   * entered by calls alone; calls inside it are resolved by the same loop.
   *
   * @throws UnsupportedOperationException when the target does not exist
   */
  private void resolveCalls(RegexNode ast, NFA.NFAState start, NFA.NFAState accept) {
    Set<NFA.NFAState> reachable = reachableFrom(start);
    Map<GroupNode, NFAFragment> callOnly = new IdentityHashMap<>();
    for (int i = 0; i < calls.size(); i++) {
      NFA.NFAState call = calls.get(i);
      SubroutineNode node = callNodes.get(i);
      if (node.name == null && node.groupNumber <= 0) {
        call.callTarget = 0;
        call.callEntry = start;
        call.callReturns = Set.of(accept);
        continue;
      }
      GroupNode group = ast.accept(new GroupFinder(node.groupNumber, node.name));
      if (group != null && node.name != null) {
        // A name stands for its number: in a branch reset (?&n) calls the first group numbered as n
        group = ast.accept(new GroupFinder(group.groupNumber, null));
      }
      NFAFragment instance = null;
      if (group != null) {
        for (NFAFragment f : groupInstances.getOrDefault(group, List.of())) {
          if (reachable.contains(f.entry) && (instance == null || f.entry.id < instance.entry.id)) {
            instance = f;
          }
        }
      }
      if (instance == null && group != null) {
        instance = callOnly.get(group);
        if (instance == null) {
          instance = group.accept(this);
          callOnly.put(group, instance);
        }
      }
      if (instance == null) {
        throw new UnsupportedOperationException("Subroutine call to a missing group: " + node);
      }
      call.callTarget = group.groupNumber;
      call.callEntry = instance.entry.getEpsilonTransitions().get(0);
      call.callReturns = instance.exits;
    }
  }

  /**
   * States reachable from {@code start} outside lookaround bodies: epsilon, character, counted-loop
   * and conditional edges.
   */
  private Set<NFA.NFAState> reachableFrom(NFA.NFAState start) {
    NFA.NFAState[] byId = allStates.toArray(new NFA.NFAState[0]);
    Set<NFA.NFAState> seen = new HashSet<>();
    ArrayDeque<NFA.NFAState> queue = new ArrayDeque<>();
    seen.add(start);
    queue.add(start);
    while (!queue.isEmpty()) {
      NFA.NFAState s = queue.poll();
      List<NFA.NFAState> next = new ArrayList<>(s.getEpsilonTransitions());
      for (NFA.Transition t : s.getTransitions()) {
        next.add(t.target);
      }
      if (s.countedLoopId != null) {
        next.add(byId[s.countedLoopBodyEntryId]);
        next.add(byId[s.countedLoopStopId]);
      }
      if (s.thenBranch != null) {
        next.add(s.thenBranch);
      }
      if (s.elseBranch != null) {
        next.add(s.elseBranch);
      }
      for (NFA.NFAState t : next) {
        if (seen.add(t)) {
          queue.add(t);
        }
      }
    }
    return seen;
  }

  private NFA.NFAState createState() {
    if (allStates.size() >= MAX_NFA_STATES) {
      // UnsupportedOperationException (unchecked, required by the RegexVisitor interface) is
      // mapped to the public UnsupportedPatternException by RuntimeCompiler's catch block —
      // same path other codegen guards use.
      throw new UnsupportedOperationException(
          "Pattern expands to more than "
              + MAX_NFA_STATES
              + " NFA states (nested bounded quantifiers such as {n,m} multiply their copy"
              + " counts); refusing to build - pattern is too expensive to compile natively");
    }
    NFA.NFAState state = new NFA.NFAState(nextStateId++);
    allStates.add(state);
    return state;
  }

  @Override
  public NFAFragment visitLiteral(LiteralNode node) {
    NFA.NFAState entry = createState();
    NFA.NFAState exit = createState();

    // Check for epsilon (empty match) - represented as (char)0
    if (node instanceof EpsilonNode) {
      // Epsilon transition: entry --ε--> exit (no character consumption)
      entry.addEpsilonTransition(exit);
    } else {
      // Simple transition: entry --[char]--> exit
      entry.addTransition(CharSet.of(node.ch), exit);
    }

    return new NFAFragment(entry, exit);
  }

  @Override
  public NFAFragment visitCharClass(CharClassNode node) {
    // Character class transition
    NFA.NFAState entry = createState();
    NFA.NFAState exit = createState();

    CharSet charset = node.negated ? node.chars.complement() : node.chars;
    entry.addTransition(charset, exit);

    return new NFAFragment(entry, exit);
  }

  @Override
  public NFAFragment visitConcat(ConcatNode node) {
    if (node.children.isEmpty()) {
      // Empty concat - epsilon transition
      NFA.NFAState state = createState();
      return new NFAFragment(state, state);
    }

    // Chain fragments: frag1 -> frag2 -> frag3
    NFAFragment result = node.children.get(0).accept(this);

    for (int i = 1; i < node.children.size(); i++) {
      NFAFragment next = node.children.get(i).accept(this);

      // Connect result exits to next entry via epsilon
      for (NFA.NFAState exit : result.exits) {
        exit.addEpsilonTransition(next.entry);
      }

      result = new NFAFragment(result.entry, next.exits);
    }

    return result;
  }

  @Override
  public NFAFragment visitAlternation(AlternationNode node) {
    // Epsilons are added left-to-right: first alternative = highest Perl thread priority.
    // This ordering is load-bearing for SubsetConstructor.orderedEpsilonClosure — do not reorder.
    NFA.NFAState entry = createState();
    Set<NFA.NFAState> allExits = new HashSet<>();

    for (RegexNode alt : node.alternatives) {
      NFAFragment altFrag = alt.accept(this);
      entry.addEpsilonTransition(altFrag.entry);
      allExits.addAll(altFrag.exits);
    }

    return new NFAFragment(entry, allExits);
  }

  @Override
  public NFAFragment visitQuantifier(QuantifierNode node) {
    Integer pinGroup = pinGroupOf(node);
    int savedDepth = repeatDepth;
    // A possessive repeat finishes its own iterations before the continuation runs, so groups
    // inside it keep their last iteration: outer repeats do not reach through it.
    if (node.possessive) repeatDepth = 0;
    else if (node.max == -1 || node.max > 1) repeatDepth++;
    // + and * become {1,} and {0,} so exits after min iterations stay distinguishable.
    NFAFragment fragment =
        pinGroup != null
            ? buildCountedQuantifier(node.child, node.min, node.max, true, pinGroup)
            : buildQuantifier(node);
    repeatDepth = savedDepth;
    return fragment;
  }

  /**
   * Group number to pin for {@code node}, or null. java.util.regex compiles a greedy {@code
   * (X){min,max}} with a deterministic body to GroupCurly, which on success after more than min
   * iterations rewrites the group to that invocation's last iteration; when an outer repeat
   * re-enters the group, the earliest such invocation wins over later iterations ({@code
   * (?:(a){1,2})+} on "aaa": group 1 = [1,2)). {@code ?} compiles to Ques and is not affected.
   */
  private Integer pinGroupOf(QuantifierNode node) {
    if (repeatDepth == 0 || !node.greedy || node.possessive || node == atomicBody) return null;
    if (node.max != -1 && node.max <= node.min) return null;
    if (node.min == 0 && node.max == 1) return null;
    if (!(node.child instanceof GroupNode)) return null;
    GroupNode group = (GroupNode) node.child;
    if (!group.capturing || group.atomic || !group.child.accept(DETERMINISTIC_BODY)) return null;
    return group.groupNumber;
  }

  /**
   * Bodies java.util.regex treats as deterministic for GroupCurly, restricted to a conservative
   * subset: non-empty sequences of literals and character classes, optionally wrapped in
   * non-capturing groups.
   */
  private static final RegexVisitor<Boolean> DETERMINISTIC_BODY =
      new RegexVisitor<>() {
        @Override
        public Boolean visitLiteral(LiteralNode node) {
          return !(node instanceof EpsilonNode);
        }

        @Override
        public Boolean visitCharClass(CharClassNode node) {
          return true;
        }

        @Override
        public Boolean visitConcat(ConcatNode node) {
          if (node.children.isEmpty()) return false;
          for (RegexNode child : node.children) {
            if (!child.accept(this)) return false;
          }
          return true;
        }

        @Override
        public Boolean visitAlternation(AlternationNode node) {
          return false;
        }

        @Override
        public Boolean visitQuantifier(QuantifierNode node) {
          return false;
        }

        @Override
        public Boolean visitGroup(GroupNode node) {
          return !node.capturing && !node.atomic && node.child.accept(this);
        }

        @Override
        public Boolean visitAnchor(AnchorNode node) {
          return false;
        }

        @Override
        public Boolean visitBackreference(BackreferenceNode node) {
          return false;
        }

        @Override
        public Boolean visitAssertion(AssertionNode node) {
          return false;
        }

        @Override
        public Boolean visitSubroutine(SubroutineNode node) {
          return false;
        }

        @Override
        public Boolean visitConditional(ConditionalNode node) {
          return false;
        }

        @Override
        public Boolean visitBranchReset(BranchResetNode node) {
          return false;
        }

        @Override
        public Boolean visitGrapheme(GraphemeNode node) {
          return false;
        }
      };

  private NFAFragment buildQuantifier(QuantifierNode node) {
    NFAFragment child = node.child.accept(this);

    boolean lazy = lazyAware && !node.greedy && !node.possessive;

    if (node.min == 0 && node.max == 1) {
      NFA.NFAState newEntry = createState();

      if (lazy) {
        // X? lazy: skip first (prefer zero-match), then try-match.
        // A single skipFwd is created at newEntry (not per child exit): the skip decision
        // is made at the single entry point (newEntry), not at each child exit.  This is
        // semantically correct because there is exactly one epsilon source (newEntry), so
        // per-exit forwarders would not add any dedup safety here.
        // exits = {skipFwd} ∪ child.exits so concat wires both the skip path and the
        // consumed-child path to the next fragment.  build() wires skipFwd → accept.
        NFA.NFAState skipFwd = createState();
        newEntry.addEpsilonTransition(skipFwd); // skip — build() wires skipFwd → accept
        newEntry.addEpsilonTransition(child.entry); // try-match
        Set<NFA.NFAState> exits = new HashSet<>(child.exits);
        exits.add(skipFwd);
        return new NFAFragment(newEntry, exits);
      }

      // ? : greedy optional — try-match epsilon added first (higher priority than skip).
      // Skip path (newEntry itself in exits) gets its epsilon appended later by build().
      // This ordering is load-bearing for SubsetConstructor.orderedEpsilonClosure.
      newEntry.addEpsilonTransition(child.entry);

      Set<NFA.NFAState> exits = new HashSet<>(child.exits);
      exits.add(newEntry); // can skip entirely

      return new NFAFragment(newEntry, exits);

    } else if (node.min == 0 && node.max == -1) {
      NFA.NFAState newEntry = createState();

      if (lazy) {
        // X* lazy: at newEntry — skip first (prefer zero-match), then try-match
        NFA.NFAState newEntrySkip = createState();
        newEntry.addEpsilonTransition(newEntrySkip); // skip — build() wires to accept
        newEntry.addEpsilonTransition(child.entry); // try-match

        // At each child exit: prefer accept (stop), then loop
        Set<NFA.NFAState> exits = new HashSet<>();
        exits.add(newEntrySkip);
        for (NFA.NFAState exit : child.exits) {
          NFA.NFAState acceptFwd = createState();
          exit.addEpsilonTransition(acceptFwd); // stop — build() wires to accept
          exit.addEpsilonTransition(child.entry); // loop
          exits.add(acceptFwd);
        }
        return new NFAFragment(newEntry, exits);
      }

      // * : greedy zero-or-more — try-match epsilon added first (higher priority than skip).
      // This ordering is load-bearing for SubsetConstructor.orderedEpsilonClosure.
      newEntry.addEpsilonTransition(child.entry);

      // Loop back from exits to entry
      for (NFA.NFAState exit : child.exits) {
        exit.addEpsilonTransition(child.entry);
      }

      Set<NFA.NFAState> exits = new HashSet<>(child.exits);
      exits.add(newEntry); // can match zero times

      return new NFAFragment(newEntry, exits);

    } else if (node.min == 1 && node.max == -1) {
      if (lazy) {
        // X+ lazy: first iteration mandatory (no change at entry).
        // At each child exit: prefer accept (stop), then loop.
        Set<NFA.NFAState> exits = new HashSet<>();
        for (NFA.NFAState exit : child.exits) {
          NFA.NFAState acceptFwd = createState();
          exit.addEpsilonTransition(acceptFwd); // stop — build() wires to accept
          exit.addEpsilonTransition(child.entry); // loop
          exits.add(acceptFwd);
        }
        return new NFAFragment(child.entry, exits);
      }

      // + : one or more
      // Loop back from exits to entry
      for (NFA.NFAState exit : child.exits) {
        exit.addEpsilonTransition(child.entry);
      }

      return child; // must match at least once

    } else {
      // {n}, {n,m} : counted quantifier
      return buildCountedQuantifier(node.child, node.min, node.max, node.greedy, null);
    }
  }

  /**
   * @param pinGroup when non-null (greedy only), every exit taken after more than {@code min}
   *     iterations is routed through a {@link NFA.NFAState#pinGroup} forwarder; a lowered counted
   *     loop carries it as {@link NFA.NFAState#countedLoopPinGroup} instead
   */
  private NFAFragment buildCountedQuantifier(
      RegexNode child, int min, int max, boolean greedy, Integer pinGroup) {
    boolean lazy = lazyAware && !greedy;

    List<NFAFragment> fragments = new ArrayList<>();
    if (max > min) {
      // {n,m}: build one child copy first to measure its real state cost, then decide:
      // small tails unroll exactly as before (every existing strategy stays eligible), large
      // tails lower to a counted loop (one body copy + counter marker) so nested quantifiers
      // cannot multiply into monster NFAs (the semver {0,256} family: 567k states, 2.3s
      // compile, ~100x-JDK match — see find-bounded-quantifier-regression).
      int sizeBefore = allStates.size();
      NFAFragment first = child.accept(this);
      int childCost = Math.max(1, allStates.size() - sizeBefore);
      int tailCopies = max - min;
      if ((long) tailCopies * childCost > COUNTED_LOOP_UNROLL_BUDGET) {
        return buildCountedLoopFragment(child, first, min, tailCopies, lazy, pinGroup);
      }
      // Unroll, preserving the original state-id sequence: `first` is copy #1 of the
      // required run (min >= 1) or of the optional run (min == 0).
      fragments.add(first);
      for (int i = 1; i < min; i++) {
        fragments.add(child.accept(this));
      }
      int optionalToBuild = tailCopies - (min == 0 ? 1 : 0);
      for (int i = 0; i < optionalToBuild; i++) {
        fragments.add(child.accept(this));
      }
    } else {
      // {n} exact or {n,} unbounded: original construction, byte-identical.
      for (int i = 0; i < min; i++) {
        fragments.add(child.accept(this));
      }
    }

    if (max == -1) {
      // {n,} : n or more
      // Add one more with loop back
      NFAFragment last = child.accept(this);
      if (lazy) {
        // Lazy tail loop: prefer accept (stop), then loop
        Set<NFA.NFAState> lazyExits = new HashSet<>();
        for (NFA.NFAState exit : last.exits) {
          NFA.NFAState acceptFwd = createState();
          exit.addEpsilonTransition(acceptFwd); // stop — build() wires to accept
          exit.addEpsilonTransition(last.entry); // loop
          lazyExits.add(acceptFwd);
        }
        fragments.add(new NFAFragment(last.entry, lazyExits));
      } else {
        for (NFA.NFAState exit : last.exits) {
          exit.addEpsilonTransition(last.entry); // loop
        }
        fragments.add(last);
      }
    } else if (max > min) {
      // {n,m} : between n and m — optional copies were already built above (same count,
      // same order as the original inline loop), so nothing more to do here.
    }

    // Chain all fragments
    if (fragments.isEmpty()) {
      NFA.NFAState state = createState();
      return new NFAFragment(state, Set.of(state));
    }

    NFAFragment result = fragments.get(0);
    Set<NFA.NFAState> allExits = new HashSet<>();

    for (int i = 1; i < fragments.size(); i++) {
      NFAFragment next = fragments.get(i);

      boolean isOptional = i >= min;
      if (isOptional) {
        if (lazy) {
          // Lazy optional: prefer skip (accept current position), then try-match next fragment.
          // Create per-exit skip forwarders so build() wires them to accept.
          NFA.NFAState choiceState = createState();
          for (NFA.NFAState exit : result.exits) {
            exit.addEpsilonTransition(choiceState);
          }
          // Single skip forwarder from choiceState (not per-exit): choiceState is the sole
          // epsilon source here, so per-exit forwarders would produce dead states for multi-exit
          // children (e.g., (a|b){2,4}?).
          NFA.NFAState skipFwd = createState();
          choiceState.addEpsilonTransition(skipFwd); // skip — build() wires to accept
          choiceState.addEpsilonTransition(next.entry); // try-match
          allExits.add(skipFwd);
          result = new NFAFragment(result.entry, next.exits);
          // Skip the greedy wiring block below (lines that connect result.exits → next.entry with
          // a direct epsilon). For lazy optionals the choiceState already establishes the
          // result→next connection via its try-match epsilon, so no additional direct exit-to-entry
          // epsilon is needed or correct.
          continue;
        }
        // Can skip this fragment
        allExits.addAll(result.exits);
      }

      // Connect result exits to next entry
      for (NFA.NFAState exit : result.exits) {
        exit.addEpsilonTransition(next.entry);
      }

      result = new NFAFragment(result.entry, next.exits);
    }

    allExits.addAll(result.exits);

    if (pinGroup != null) {
      // Appended after the continue/loop epsilons, so the pin path keeps the exit's priority.
      for (int j = min; j < fragments.size(); j++) {
        for (NFA.NFAState exit : fragments.get(j).exits) {
          NFA.NFAState pin = createState();
          pin.pinGroup = pinGroup;
          exit.addEpsilonTransition(pin);
          allExits.remove(exit);
          allExits.add(pin);
        }
      }
    }

    if (min == 0) {
      if (lazy) {
        // Lazy {0,m} or {0,}: wrap in a fresh entry state.
        // Skip (prefer zero-match) first, then try-match.
        NFA.NFAState skipEntry = createState();
        NFA.NFAState skipFwd = createState();
        skipEntry.addEpsilonTransition(skipFwd); // skip-all first — build() wires to accept
        skipEntry.addEpsilonTransition(result.entry); // try-match
        allExits.add(skipFwd);
        return new NFAFragment(skipEntry, allExits);
      }
      // Wrap the whole quantifier in a fresh epsilon-only entry state — identical to the ?
      // operator pattern. The wrapper has two epsilons (added in this order):
      //   1. → result.entry  (try-match: higher priority)
      //   2. → acceptState   (skip-all: lower priority, added later by build())
      // This prevents result.entry (a character-consuming state) from also holding a direct
      // epsilon to accept, which would make it a "mixed" state that addThread skips for chars.
      NFA.NFAState skipEntry = createState();
      skipEntry.addEpsilonTransition(result.entry); // try-match first
      allExits.add(skipEntry); // skip-all: build() adds epsilon from skipEntry to accept
      return new NFAFragment(skipEntry, allExits);
    }

    return new NFAFragment(result.entry, allExits);
  }

  /**
   * Lowered form of x{min,max} whose unrolled tail would exceed {@link #COUNTED_LOOP_UNROLL_BUDGET}
   * states: min required copies (the first is {@code body}, already built), then a single body copy
   * re-entered through a counted-loop marker state. The marker carries no outgoing epsilon
   * transitions; the counter-aware backtracking matcher interprets its iterate/stop targets (see
   * NFA.NFAState countedLoop* fields). Semantics are exactly x{min,max}: the marker permits at most
   * {@code tailCopies} = max-min further passes, and stopping is always allowed because min copies
   * precede the marker.
   */
  private NFAFragment buildCountedLoopFragment(
      RegexNode child, NFAFragment body, int min, int tailCopies, boolean lazy, Integer pinGroup) {
    NFA.NFAState stop = createState();
    NFA.NFAState marker = createState();
    int id = nextCountedLoopId++;
    marker.countedLoopId = id;
    marker.countedLoopTailMax = tailCopies;
    marker.countedLoopLazy = lazy;
    marker.countedLoopStopId = stop.id;
    marker.countedLoopPinGroup = pinGroup != null ? pinGroup : -1;

    // Required prefix: `body` is copy #1 when min >= 1; build the remaining min-1 copies and
    // chain them (linear in min — min copies never carry the multiplicative blowup).
    NFAFragment last = body;
    for (int i = 1; i < min; i++) {
      NFAFragment copy = child.accept(this);
      for (NFA.NFAState exit : last.exits) {
        exit.addEpsilonTransition(copy.entry);
      }
      last = copy;
    }
    for (NFA.NFAState exit : last.exits) {
      exit.addEpsilonTransition(marker);
    }
    // A tail pass re-runs only the last copy, the one whose exits reach the marker.
    marker.countedLoopBodyEntryId = last.entry.id;

    NFA.NFAState entry = (min == 0) ? marker : body.entry;
    return new NFAFragment(entry, Set.of(stop));
  }

  @Override
  public NFAFragment visitGroup(GroupNode node) {
    if (node.atomic) {
      // Atomic group (?>X): wrap the child fragment in entry/exit epsilon states that carry
      // atomicEntry/atomicExit markers so that PikeVM can enforce backtracking prevention.
      int atomicId = nextAtomicId++;
      // A group repeat inside the body finishes against the body's own accept, as for a possessive
      // repeat, so enclosing repeats do not pin its groups ((?:(?>(b)*c)a)+ on "bcabca": JDK
      // group 1 = [3,4)).
      int savedDepth = repeatDepth;
      RegexNode savedAtomicBody = atomicBody;
      repeatDepth = 0;
      atomicBody = node.child;
      NFAFragment child = node.child.accept(this);
      repeatDepth = savedDepth;
      atomicBody = savedAtomicBody;

      NFA.NFAState atomicEntryState = createState();
      atomicEntryState.atomicEntry = atomicId;
      atomicEntryState.addEpsilonTransition(child.entry);

      Set<NFA.NFAState> atomicExits = new HashSet<>();
      for (NFA.NFAState childExit : child.exits) {
        NFA.NFAState atomicExitState = createState();
        atomicExitState.atomicExit = atomicId;
        childExit.addEpsilonTransition(atomicExitState);
        atomicExits.add(atomicExitState);
      }

      return new NFAFragment(atomicEntryState, atomicExits);
    }

    NFAFragment child = node.child.accept(this);

    if (node.capturing) {
      // Create intermediate epsilon states to avoid overwriting nested group markers
      // Entry state marks the start of this group
      NFA.NFAState groupEntry = createState();
      groupEntry.enterGroup = node.groupNumber;
      groupEntry.addEpsilonTransition(child.entry);

      // Exit states mark the end of this group
      Set<NFA.NFAState> groupExits = new HashSet<>();
      for (NFA.NFAState childExit : child.exits) {
        NFA.NFAState groupExit = createState();
        groupExit.exitGroup = node.groupNumber;
        childExit.addEpsilonTransition(groupExit);
        groupExits.add(groupExit);
      }

      NFAFragment fragment = new NFAFragment(groupEntry, groupExits);
      if (callStates) {
        groupInstances.computeIfAbsent(node, k -> new ArrayList<>()).add(fragment);
      }
      return fragment;
    }

    return child;
  }

  @Override
  public NFAFragment visitAnchor(AnchorNode node) {
    // Anchors are zero-width assertions
    NFA.NFAState state = createState();

    switch (node.type) {
      case START:
        state.anchor = node.multiline ? NFA.AnchorType.START_MULTILINE : NFA.AnchorType.START;
        break;
      case END:
        state.anchor = node.multiline ? NFA.AnchorType.END_MULTILINE : NFA.AnchorType.END;
        break;
      case WORD_BOUNDARY:
        state.anchor = NFA.AnchorType.WORD_BOUNDARY;
        break;
      case NON_WORD_BOUNDARY:
        state.anchor = NFA.AnchorType.NON_WORD_BOUNDARY;
        break;
      case STRING_START:
        state.anchor = NFA.AnchorType.STRING_START;
        break;
      case STRING_END:
        state.anchor = NFA.AnchorType.STRING_END;
        break;
      case STRING_END_ABSOLUTE:
        state.anchor = NFA.AnchorType.STRING_END_ABSOLUTE;
        break;
      case RESET_MATCH:
        state.anchor = NFA.AnchorType.RESET_MATCH;
        break;
    }

    return new NFAFragment(state, Set.of(state));
  }

  @Override
  public NFAFragment visitBackreference(BackreferenceNode node) {
    // Backreference requires special handling
    NFA.NFAState entry = createState();
    NFA.NFAState exit = createState();

    entry.backrefCheck = node.groupNumber;
    entry.addEpsilonTransition(exit);

    return new NFAFragment(entry, exit);
  }

  @Override
  public NFAFragment visitAssertion(AssertionNode node) {
    // Assertions are zero-width: they check a condition but don't consume input
    //
    // Strategy: Create a special NFA state with assertion metadata
    // Runtime will evaluate the sub-pattern at current position

    NFA.NFAState assertionState = createState();

    // Build NFA for sub-pattern; group pins do not apply inside it.
    int savedRepeatDepth = repeatDepth;
    repeatDepth = 0;
    NFAFragment subFrag = node.subPattern.accept(this);
    repeatDepth = savedRepeatDepth;

    // Store assertion information in state metadata
    assertionState.assertionType = convertAssertionType(node.type);
    assertionState.assertionStartState = subFrag.entry;
    assertionState.assertionAcceptStates = subFrag.exits;
    assertionState.assertionWidth = node.fixedWidth;

    // Zero-width: entry and exit are the same state
    return new NFAFragment(assertionState, Set.of(assertionState));
  }

  private NFA.AssertionType convertAssertionType(AssertionNode.Type astType) {
    switch (astType) {
      case POSITIVE_LOOKAHEAD:
        return NFA.AssertionType.POSITIVE_LOOKAHEAD;
      case NEGATIVE_LOOKAHEAD:
        return NFA.AssertionType.NEGATIVE_LOOKAHEAD;
      case POSITIVE_LOOKBEHIND:
        return NFA.AssertionType.POSITIVE_LOOKBEHIND;
      case NEGATIVE_LOOKBEHIND:
        return NFA.AssertionType.NEGATIVE_LOOKBEHIND;
      default:
        throw new IllegalArgumentException("Unknown assertion type: " + astType);
    }
  }

  @Override
  public NFAFragment visitSubroutine(SubroutineNode node) {
    if (!callStates) {
      throw new UnsupportedOperationException(
          "Subroutine patterns not yet supported: (?R), (?1), etc.");
    }
    // Target, entry and returns are set by resolveCalls; the epsilons added to this state by the
    // enclosing construct are the continuation after the call.
    NFA.NFAState call = createState();
    calls.add(call);
    callNodes.add(node);
    return new NFAFragment(call, call);
  }

  @Override
  public NFAFragment visitConditional(ConditionalNode node) {
    // Conditional pattern: (?(n)then|else)
    // If group n has matched, execute then-branch, otherwise else-branch
    NFA.NFAState condState = createState();
    condState.conditionalGroup = node.condition;

    // Build then-branch
    NFAFragment thenFrag = node.thenBranch.accept(this);
    condState.thenBranch = thenFrag.entry;

    Set<NFA.NFAState> allExits = new HashSet<>(thenFrag.exits);

    // Build else-branch (if present)
    if (node.elseBranch != null) {
      NFAFragment elseFrag = node.elseBranch.accept(this);
      condState.elseBranch = elseFrag.entry;
      allExits.addAll(elseFrag.exits);
    } else {
      // No else branch - if condition fails, continue from conditional state
      allExits.add(condState);
    }

    return new NFAFragment(condState, allExits);
  }

  @Override
  public NFAFragment visitBranchReset(BranchResetNode node) {
    // Branch reset is like alternation, but group numbers are reset for each alternative
    // The parser has already handled group renumbering, so NFA construction is the same
    NFA.NFAState entry = createState();
    Set<NFA.NFAState> allExits = new HashSet<>();

    for (RegexNode alt : node.alternatives) {
      NFAFragment altFrag = alt.accept(this);
      entry.addEpsilonTransition(altFrag.entry);
      allExits.addAll(altFrag.exits);
    }

    return new NFAFragment(entry, allExits);
  }

  @Override
  public NFAFragment visitGrapheme(GraphemeNode node) {
    NFA.NFAState entry = createState();
    NFA.NFAState exit = createState();

    entry.grapheme = true;
    entry.addEpsilonTransition(exit);

    return new NFAFragment(entry, exit);
  }

  /** First capturing group in pattern order with the given number, or name when non-null. */
  public static final class GroupFinder implements RegexVisitor<GroupNode> {
    private final int number;
    private final String name;

    public GroupFinder(int number, String name) {
      this.number = number;
      this.name = name;
    }

    private GroupNode first(List<RegexNode> nodes) {
      for (RegexNode n : nodes) {
        GroupNode g = n.accept(this);
        if (g != null) {
          return g;
        }
      }
      return null;
    }

    @Override
    public GroupNode visitLiteral(LiteralNode node) {
      return null;
    }

    @Override
    public GroupNode visitCharClass(CharClassNode node) {
      return null;
    }

    @Override
    public GroupNode visitConcat(ConcatNode node) {
      return first(node.children);
    }

    @Override
    public GroupNode visitAlternation(AlternationNode node) {
      return first(node.alternatives);
    }

    @Override
    public GroupNode visitQuantifier(QuantifierNode node) {
      return node.child.accept(this);
    }

    @Override
    public GroupNode visitGroup(GroupNode node) {
      if (node.capturing && (name != null ? name.equals(node.name) : node.groupNumber == number)) {
        return node;
      }
      return node.child.accept(this);
    }

    @Override
    public GroupNode visitAnchor(AnchorNode node) {
      return null;
    }

    @Override
    public GroupNode visitBackreference(BackreferenceNode node) {
      return null;
    }

    @Override
    public GroupNode visitAssertion(AssertionNode node) {
      return node.subPattern.accept(this);
    }

    @Override
    public GroupNode visitSubroutine(SubroutineNode node) {
      return null;
    }

    @Override
    public GroupNode visitConditional(ConditionalNode node) {
      GroupNode g = node.thenBranch.accept(this);
      return g != null || node.elseBranch == null ? g : node.elseBranch.accept(this);
    }

    @Override
    public GroupNode visitBranchReset(BranchResetNode node) {
      return first(node.alternatives);
    }

    @Override
    public GroupNode visitGrapheme(GraphemeNode node) {
      return null;
    }
  }
}
