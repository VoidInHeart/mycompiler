package org.buaa.ir;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

import static org.buaa.ir.Ir.*;
import static org.buaa.ir.LoopOptimizer.NaturalLoop;

/** Strength reduction and exit-test replacement on private i32 induction variables. */
final class InductionOptimizer {
    private InductionOptimizer() { }

    private record Definition(BasicBlock block, Instruction instruction) { }
    private record Counter(Value address, Value initial, Store store, Binary increment, int step) { }
    private record Test(Compare comparison, Counter counter, Value bound, Predicate continues,
                        boolean trueContinues) { }
    private record Product(Binary expression, boolean nextIteration) { }
    private record Recurrence(Value current, int initial, int step) { }

    static boolean run(Function function) {
        ControlFlow cfg = new ControlFlow(function);
        boolean changed = false;
        for (NaturalLoop loop : LoopOptimizer.naturalLoops(cfg, function)) {
            if (!countedShape(loop)) continue;
            Analysis analysis = new Analysis(function, loop);
            changed |= analysis.fastForward() || analysis.reduce();
        }
        return changed;
    }

    /** Number of iterations permitted by the header. Unrolling must account for other exits separately. */
    static OptionalInt smallTripCount(Function function, NaturalLoop loop, int limit) {
        if (!countedShape(loop)) return OptionalInt.empty();
        Analysis analysis = new Analysis(function, loop);
        long count = tripCount(analysis.test());
        return count >= 0 && count <= limit ? OptionalInt.of((int) count) : OptionalInt.empty();
    }

    private static boolean countedShape(NaturalLoop loop) {
        if (loop.preheader() == null || loop.latches().size() != 1) return false;
        BasicBlock latch = loop.latches().iterator().next();
        return latch != loop.header() && last(latch) instanceof Jump jump && jump.target() == loop.header();
    }

    private static Instruction last(BasicBlock block) {
        return block.instructions().get(block.instructions().size() - 1);
    }

    private static final class Analysis {
        private final Function function;
        private final NaturalLoop loop;
        private final BasicBlock latch;
        private final Map<Value, Definition> definitions = new HashMap<>();
        private final Map<Value, Counter> counters = new LinkedHashMap<>();

        Analysis(Function function, NaturalLoop loop) {
            this.function = function;
            this.loop = loop;
            latch = loop.latches().iterator().next();
            for (BasicBlock block : function.blocks()) {
                for (Instruction instruction : block.instructions()) {
                    if (instruction.result() != null) {
                        definitions.put(instruction.result(), new Definition(block, instruction));
                    }
                }
            }
            findCounters();
        }

        private void findCounters() {
            Set<Value> local = IrOps.privateScalars(function);
            Map<Value, Integer> writes = new HashMap<>();
            for (BasicBlock block : loop.blocks()) {
                for (Instruction instruction : block.instructions()) {
                    if (instruction instanceof Store store) writes.merge(store.address(), 1, Integer::sum);
                }
            }
            Map<Value, Value> initial = new HashMap<>();
            for (Instruction instruction : loop.preheader().instructions()) {
                if (instruction instanceof Store store) initial.put(store.address(), store.value());
            }
            for (Instruction instruction : latch.instructions()) {
                if (!(instruction instanceof Store store) || !store.value().type().equals(Type.I32)
                        || !local.contains(store.address()) || writes.get(store.address()) != 1
                        || !(definition(store.value()) instanceof Binary increment)) continue;
                Value constant = increment.right();
                Value previous = increment.left();
                if (increment.operation() == BinaryOp.ADD && previous.isConstant()) {
                    previous = increment.right();
                    constant = increment.left();
                }
                if (!constant.isConstant() || !(definition(previous) instanceof Load load)
                        || !load.address().equals(store.address())) continue;
                // A value read before the loop cannot be the current value on the next iteration.
                BasicBlock loadedIn = definitions.get(previous).block();
                if (!loop.blocks().contains(loadedIn) || (loadedIn == latch &&
                        latch.instructions().indexOf(load) > latch.instructions().indexOf(store))) continue;
                int step = integer(constant);
                if (increment.operation() == BinaryOp.SUB) step = -step;
                else if (increment.operation() != BinaryOp.ADD) continue;
                if (step != 0) counters.put(store.address(),
                        new Counter(store.address(), initial.get(store.address()), store, increment, step));
            }
        }

        private Instruction definition(Value value) {
            Definition entry = definitions.get(value);
            return entry == null ? null : entry.instruction();
        }

        private Test test() {
            if (!(last(loop.header()) instanceof Branch branch)) return null;
            boolean trueContinues = loop.blocks().contains(branch.whenTrue());
            if (trueContinues == loop.blocks().contains(branch.whenFalse())) return null;
            Value condition = branch.condition();
            // The frontend represents a relational expression as zext(icmp), then tests it against zero.
            while (definition(condition) instanceof Compare comparison) {
                Value input = zeroTestInput(comparison);
                if (input != null && definition(input) instanceof Cast cast && cast.operation() == CastOp.ZEXT
                        && cast.operand().type().equals(Type.I1)) input = cast.operand();
                if (input != null && input.type().equals(Type.I1) && definition(input) instanceof Compare) {
                    if (comparison.predicate() == Predicate.EQ) trueContinues = !trueContinues;
                    condition = input;
                    continue;
                }
                // Changing this comparison in place requires a fresh condition value every header visit.
                if (definitions.get(condition).block() != loop.header()) return null;
                Predicate predicate = comparison.predicate();
                Value index = comparison.left(), bound = comparison.right();
                if (index.isConstant()) {
                    index = comparison.right();
                    bound = comparison.left();
                    predicate = reverse(predicate);
                }
                if (!(definition(index) instanceof Load load) || definitions.get(index).block() != loop.header()) {
                    return null;
                }
                Counter counter = counters.get(load.address());
                return counter == null ? null : new Test(comparison, counter, bound,
                        trueContinues ? predicate : negate(predicate), trueContinues);
            }
            return null;
        }

        /** Collapse independent i32 recurrences. The original entry check still guards zero trips. */
        boolean fastForward() {
            Test test = test();
            if (test == null || loop.blocks().size() != 2 || LoopOptimizer.headerValuesEscape(function, loop)) {
                return false;
            }
            long count = tripCount(test);
            int step = test.counter().step();
            if (count < 0) {
                // A strict unit step reaches the invariant bound before signed wraparound.
                if (!(step == 1 && test.continues() == Predicate.SLT
                        || step == -1 && test.continues() == Predicate.SGT)) return false;
                Definition limit = definitions.get(test.bound());
                if (limit != null && loop.blocks().contains(limit.block())) return false;
            }
            for (BasicBlock block : loop.blocks()) {
                for (Instruction i : block.instructions()) {
                    if (i instanceof Store store) {
                        if (!counters.containsKey(store.address())) return false;
                    } else if (i instanceof Load load) {
                        if (!counters.containsKey(load.address())) return false;
                    } else if (i instanceof Binary binary) {
                        if (binary.operation() != BinaryOp.ADD && binary.operation() != BinaryOp.SUB) return false;
                    } else if (!(i instanceof Compare || i instanceof Cast || i.terminator())) return false;
                }
            }
            Branch branch = (Branch) last(loop.header());
            BasicBlock exit = branch.whenTrue() == latch ? branch.whenFalse() : branch.whenTrue();
            List<Instruction> body = latch.instructions();
            body.clear();
            Value trips = constant((int) count);
            if (count < 0 && counters.size() > 1) {
                Value start = function.temporary(Type.I32);
                body.add(new Load(start, test.counter().address()));
                trips = function.temporary(Type.I32);
                body.add(step == 1 ? new Binary(trips, BinaryOp.SUB, test.bound(), start)
                        : new Binary(trips, BinaryOp.SUB, start, test.bound()));
            }
            for (Counter counter : counters.values()) {
                if (count < 0 && counter == test.counter()) {
                    body.add(new Store(test.bound(), counter.address()));
                    continue;
                }
                // Both the original updates and this product wrap modulo 2^32, even for
                // a dynamic trip count larger than INT_MAX.
                Value old = function.temporary(Type.I32);
                Value delta = function.temporary(Type.I32);
                Value result = function.temporary(Type.I32);
                body.add(new Load(old, counter.address()));
                body.add(new Binary(delta, BinaryOp.MUL, trips, constant(counter.step())));
                body.add(new Binary(result, BinaryOp.ADD, old, delta));
                body.add(new Store(result, counter.address()));
            }
            body.add(new Jump(exit));
            return true;
        }

        boolean reduce() {
            Test test = test();
            long count = tripCount(test);
            boolean replaceGuard = count >= 0 && test.continues() != Predicate.NE && test.continues() != Predicate.EQ;
            List<Recurrence> alternatives = new ArrayList<>();
            Map<Value, Value> replacements = new HashMap<>();
            for (Counter counter : counters.values()) {
                for (var group : products(counter).entrySet()) {
                    int factor = group.getKey();
                    // A shift already costs one operation. Add a recurrence only when it can also
                    // take over the loop test and make the original counter dead.
                    if (Integer.bitCount(factor) == 1) {
                        if (!replaceGuard || test.counter() != counter || !distinctUntil(counter.step() * factor, count)) {
                            continue;
                        }
                        Set<Value> removed = new HashSet<>();
                        removed.add(test.comparison().result());
                        for (Product p : group.getValue()) removed.add(p.expression().result());
                        if (hasOtherUses(counter, removed)) continue;
                    }
                    Value current = reduceProducts(counter, factor, group.getValue(), replacements);
                    if (test != null && test.counter() == counter && count >= 0) {
                        alternatives.add(new Recurrence(current, integer(counter.initial()) * factor,
                                counter.step() * factor));
                    }
                }
            }
            if (replaceGuard) replaceTest(test, count, alternatives);
            if (!replacements.isEmpty()) {
                // Include dominated exits. An SSA product can have consumers outside its defining loop.
                for (BasicBlock block : function.blocks()) {
                    block.instructions().removeIf(i -> replacements.containsKey(i.result()));
                    block.instructions().replaceAll(i -> IrOps.rewrite(i, v -> replacements.getOrDefault(v, v)));
                }
            }
            return replaceGuard || !replacements.isEmpty();
        }

        private Map<Integer, List<Product>> products(Counter counter) {
            Map<Integer, List<Product>> result = new LinkedHashMap<>();
            for (BasicBlock block : loop.blocks()) {
                for (Instruction instruction : block.instructions()) {
                    if (!(instruction instanceof Binary binary)) continue;
                    Value operand = binary.left(), constant = binary.right();
                    int factor;
                    if (binary.operation() == BinaryOp.MUL) {
                        if (operand.isConstant()) {
                            constant = operand;
                            operand = binary.right();
                        }
                        if (!constant.isConstant()) continue;
                        factor = integer(constant);
                    } else if (binary.operation() == BinaryOp.SHL && constant.isConstant()) {
                        int shift = integer(constant);
                        if (shift < 0 || shift >= 32) continue;
                        factor = 1 << shift;
                    } else continue;
                    if (factor == 0 || factor == 1) continue;
                    boolean next = operand.equals(counter.increment().result());
                    if (!next) {
                        if (!(definition(operand) instanceof Load load) || !load.address().equals(counter.address())
                                || !loop.blocks().contains(definitions.get(operand).block())) continue;
                        // A use after the update may still refer to an earlier SSA load.
                        next = definitions.get(operand).block() == latch
                                && latch.instructions().indexOf(load) > latch.instructions().indexOf(counter.store());
                    }
                    result.computeIfAbsent(factor, ignored -> new ArrayList<>()).add(new Product(binary, next));
                }
            }
            return result;
        }

        private Value reduceProducts(Counter counter, int factor, List<Product> products, Map<Value, Value> replacements) {
            Value slot = function.allocate(Type.I32);
            Value initial = counter.initial();
            List<Instruction> initialization = new ArrayList<>();
            if (initial == null) {
                initial = function.temporary(Type.I32);
                Load load = new Load(initial, counter.address());
                initialization.add(load);
                definitions.put(initial, new Definition(loop.preheader(), load));
            }
            Value scaled;
            if (initial.isConstant()) scaled = constant(integer(initial) * factor);
            else {
                scaled = function.temporary(Type.I32);
                initialization.add(new Binary(scaled, BinaryOp.MUL, initial, constant(factor)));
            }
            initialization.add(new Store(scaled, slot));
            List<Instruction> before = loop.preheader().instructions();
            before.addAll(before.size() - 1, initialization);

            Value current = loadAtHeader(slot);
            Value next = function.temporary(Type.I32);
            List<Instruction> incrementBlock = definitions.get(counter.increment().result()).block().instructions();
            incrementBlock.add(incrementBlock.indexOf(counter.increment()) + 1,
                    new Binary(next, BinaryOp.ADD, current, constant(counter.step() * factor)));
            latch.instructions().add(latch.instructions().indexOf(counter.store()) + 1, new Store(next, slot));
            for (Product product : products) {
                replacements.put(product.expression().result(), product.nextIteration() ? next : current);
            }
            return current;
        }

        private Value loadAtHeader(Value address) {
            Value current = function.temporary(Type.I32);
            Load load = new Load(current, address);
            loop.header().instructions().add(0, load);
            definitions.put(current, new Definition(loop.header(), load));
            return current;
        }

        private void replaceTest(Test test, long count, List<Recurrence> alternatives) {
            // A scaled induction variable can wrap earlier than the original. Equality with its
            // final value is a valid exit test only if its modular period exceeds the trip count.
            Recurrence chosen = alternatives.stream().filter(r -> distinctUntil(r.step(), count)).findFirst().orElse(null);
            if (chosen == null) {
                for (Counter other : counters.values()) {
                    if (other == test.counter() || other.initial() == null || !other.initial().isConstant()
                            || !distinctUntil(other.step(), count) || !hasOtherUses(other, Set.of())) continue;
                    Value current = loadAtHeader(other.address());
                    chosen = new Recurrence(current, integer(other.initial()), other.step());
                    break;
                }
            }
            Compare original = test.comparison();
            if (chosen == null) {
                Value current = original.left().isConstant() ? original.right() : original.left();
                chosen = new Recurrence(current, integer(test.counter().initial()), test.counter().step());
            }
            int exit = chosen.initial() + (int) count * chosen.step();
            List<Instruction> header = loop.header().instructions();
            header.set(header.indexOf(original), new Compare(original.result(),
                    test.trueContinues() ? Predicate.NE : Predicate.EQ, chosen.current(), constant(exit)));
        }

        /** Check whether any consumer besides the original recurrence will need the counter. */
        private boolean hasOtherUses(Counter counter, Set<Value> replacedConsumers) {
            for (BasicBlock block : function.blocks()) {
                for (Instruction instruction : block.instructions()) {
                    if (block == latch && instruction.equals(counter.store()) || instruction.equals(counter.increment())
                            || instruction.result() != null && replacedConsumers.contains(instruction.result())) continue;
                    for (Value operand : IrOps.operands(instruction)) {
                        if (operand.equals(counter.increment().result())) return true;
                        if (definition(operand) instanceof Load load && load.address().equals(counter.address())) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    private static Value zeroTestInput(Compare comparison) {
        if (comparison.predicate() != Predicate.NE && comparison.predicate() != Predicate.EQ) return null;
        if (comparison.right().isConstant() && integer(comparison.right()) == 0) return comparison.left();
        if (comparison.left().isConstant() && integer(comparison.left()) == 0) return comparison.right();
        return null;
    }

    private static Predicate reverse(Predicate p) {
        return switch (p) {
            case SLT -> Predicate.SGT;
            case SLE -> Predicate.SGE;
            case SGT -> Predicate.SLT;
            case SGE -> Predicate.SLE;
            default -> p;
        };
    }

    private static Predicate negate(Predicate p) {
        return switch (p) {
            case EQ -> Predicate.NE;
            case NE -> Predicate.EQ;
            case SLT -> Predicate.SGE;
            case SLE -> Predicate.SGT;
            case SGT -> Predicate.SLE;
            case SGE -> Predicate.SLT;
        };
    }

    /** Return -1 when the first failing test cannot be proven without signed wraparound. */
    private static long tripCount(Test test) {
        if (test == null || test.counter().initial() == null || !test.counter().initial().isConstant()
                || !test.bound().isConstant()) return -1;
        long start = integer(test.counter().initial()), bound = integer(test.bound()), step = test.counter().step();
        long n = switch (test.continues()) {
            case SLT -> start >= bound ? 0 : step <= 0 ? -1 : (bound - start + step - 1) / step;
            case SLE -> start > bound ? 0 : step <= 0 ? -1 : (bound - start) / step + 1;
            case SGT -> start <= bound ? 0 : step >= 0 ? -1 : (start - bound - step - 1) / -step;
            case SGE -> start < bound ? 0 : step >= 0 ? -1 : (start - bound) / -step + 1;
            case EQ -> start == bound ? 1 : 0;
            case NE -> (bound - start) % step == 0 ? (bound - start) / step : -1;
        };
        long end = start + n * step;
        return n >= 0 && end >= Integer.MIN_VALUE && end <= Integer.MAX_VALUE ? n : -1;
    }

    private static boolean distinctUntil(int step, long count) {
        long period = 1L << (32 - Integer.numberOfTrailingZeros(step));
        return count < period;
    }

    private static int integer(Value value) { return Integer.parseInt(value.name()); }
    private static Value constant(int number) { return Value.constant(Type.I32, number); }
}
