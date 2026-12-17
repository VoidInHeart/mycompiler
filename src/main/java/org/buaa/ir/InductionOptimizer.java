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

    record UnitStride(Value address, Value bound, boolean ascending, Predicate predicate) {
        boolean inclusive() { return predicate == Predicate.SLE || predicate == Predicate.SGE; }
    }

    /** The unsigned distance to the invariant bound is safe to group after the entry test. */
    static UnitStride unitStride(Function function, NaturalLoop loop) {
        if (!countedShape(loop)) return null;
        Analysis analysis = new Analysis(function, loop);
        return analysis.unitStride(analysis.test());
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
        private final Set<Value> local;
        private final Map<Value, Definition> definitions = new HashMap<>();
        private final Map<Value, Counter> counters = new LinkedHashMap<>();

        Analysis(Function function, NaturalLoop loop) {
            this.function = function;
            this.loop = loop;
            latch = loop.latches().iterator().next();
            local = IrOps.privateScalars(function);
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
                if (!(definition(index) instanceof Load candidate) || !counters.containsKey(candidate.address())
                        || definitions.get(index).block() != loop.header()) {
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

        private UnitStride unitStride(Test test) {
            if (test == null) return null;
            Definition limit = definitions.get(test.bound());
            if (limit != null && loop.blocks().contains(limit.block())) return null;
            int step = test.counter().step();
            boolean reachesBound = switch (test.continues()) {
                case SLT, SLE -> step == 1;
                case SGT, SGE -> step == -1;
                case NE -> step == 1 || step == -1; // modulo 2^32, even across signed wrap
                default -> false;
            };
            return reachesBound ? new UnitStride(test.counter().address(), test.bound(), step == 1,
                    test.continues()) : null;
        }

        /** At iteration t the expression is (optional accumulator) + first + t * step. */
        private record Linear(Value accumulator, Value first, int step) {
            static Linear invariant(Value value) { return new Linear(null, value, 0); }
        }

        private static Linear combine(Binary b, Linear left, Linear right) {
            Value a = left.accumulator(), c = right.accumulator();
            if (b.operation() == BinaryOp.ADD && (a == null || c == null)) {
                return new Linear(a == null ? c : a, b.result(), left.step() + right.step());
            }
            if (b.operation() == BinaryOp.SUB && c == null) {
                return new Linear(a, b.result(), left.step() - right.step());
            }
            if (a != null || c != null) return null;
            if (b.operation() == BinaryOp.MUL) {
                if (b.left().isConstant()) return new Linear(null, b.result(), integer(b.left()) * right.step());
                if (b.right().isConstant()) return new Linear(null, b.result(), integer(b.right()) * left.step());
            }
            if (b.operation() == BinaryOp.SHL && b.right().isConstant()) {
                return new Linear(null, b.result(), left.step() << integer(b.right()));
            }
            return null;
        }

        /** Rebuild the first increment with the accumulator set to zero. No writes are
         * emitted until all terms are known, so one sum cannot see another's updated value. */
        private boolean collectSums(List<Instruction> first, List<Linear> sums) {
            Map<Value, Linear> terms = new HashMap<>();
            Set<Value> written = new HashSet<>();
            for (Instruction i : latch.instructions()) {
                if (i instanceof Load load) {
                    Value slot = load.address();
                    if (!local.contains(slot) || written.contains(slot) || !load.result().type().equals(Type.I32)) {
                        return false;
                    }
                    Counter counter = counters.get(slot);
                    if (counter == null) terms.put(load.result(), new Linear(slot, constant(0), 0));
                    else {
                        first.add(load);
                        terms.put(load.result(), new Linear(null, load.result(), counter.step()));
                    }
                } else if (i instanceof Binary b && b.result().type().equals(Type.I32)) {
                    Linear left = terms.getOrDefault(b.left(), Linear.invariant(b.left()));
                    Linear right = terms.getOrDefault(b.right(), Linear.invariant(b.right()));
                    Linear result = combine(b, left, right);
                    if (result == null) return false;
                    terms.put(b.result(), result);
                    first.add(new Binary(b.result(), b.operation(), left.first(), right.first()));
                } else if (i instanceof Store store) {
                    if (!written.add(store.address())) return false;
                    if (counters.containsKey(store.address())) continue;
                    Linear update = terms.get(store.value());
                    if (update == null || !store.address().equals(update.accumulator())) return false;
                    sums.add(update);
                } else if (!(i instanceof Jump)) return false;
            }
            return true;
        }

        private Value emit(List<Instruction> body, BinaryOp op, Value x, Value y) {
            Value result = function.temporary(Type.I32);
            body.add(new Binary(result, op, x, y));
            return result;
        }

        /** Divide the even factor before multiplication. The unsigned count may use all
         * 32 bits, and dividing the wrapped product would lose a significant bit. */
        private Value triangular(List<Instruction> body, Value n) {
            Value half = emit(body, BinaryOp.LSHR, n, constant(1));
            Value previous = emit(body, BinaryOp.SUB, n, constant(1));
            Value lowBit = emit(body, BinaryOp.AND, n, constant(1));
            Value odd = emit(body, BinaryOp.ADD, previous, lowBit);
            return emit(body, BinaryOp.MUL, half, odd);
        }

        private record Batch(Value low, Value high, Value stride, boolean inclusive) { }

        /** Per-iteration change of one side of the comparison. The slope of a sum's
         * increment must be zero for that sum itself to advance by a fixed step. */
        private Value change(Value operand, List<Linear> sums) {
            Definition def = definitions.get(operand);
            if (def == null || !loop.blocks().contains(def.block())) return constant(0);
            if (!(def.instruction() instanceof Load load)) return null;
            Counter counter = counters.get(load.address());
            if (counter != null) return constant(counter.step());
            for (Linear sum : sums) {
                if (load.address().equals(sum.accumulator())) return sum.step() == 0 ? sum.first() : null;
            }
            return constant(0);
        }

        /** Normalize to low < high or low <= high. The two sides may both advance
         * towards each other, but neither may wrap before the final update. */
        private Batch batch(Branch branch, List<Linear> sums, List<Instruction> first) {
            if (!(definition(branch.condition()) instanceof Compare c)
                    || !c.left().type().equals(Type.I32)) return null;
            Predicate p = branch.whenTrue() == latch ? c.predicate() : negate(c.predicate());
            if (p == Predicate.EQ || p == Predicate.NE) return null;
            boolean reverse = p == Predicate.SGT || p == Predicate.SGE;
            Value low = reverse ? c.right() : c.left(), high = reverse ? c.left() : c.right();
            Value up = change(low, sums), down = change(high, sums);
            if (up == null || down == null) return null;
            Value stride;
            if (up.isConstant() && down.isConstant()) {
                long closing = (long) integer(up) - integer(down);
                if (integer(up) < 0 || integer(down) > 0 || closing <= 0 || closing > Integer.MAX_VALUE) return null;
                stride = constant((int) closing);
            } else if (constant(0).equals(down)) stride = up;
            else if (constant(0).equals(up)) stride = emit(first, BinaryOp.SUB, constant(0), down);
            else return null;
            return new Batch(low, high, stride, p == Predicate.SLE || p == Predicate.SGE);
        }

        /** The header already proved the first iteration runs. The unsigned distance
         * (minus one for a strict test) counts the remaining units before crossing.
         * Clearing its sign bit may shorten the batch but never skips a failed test.
         * Recheck the original condition afterwards, including after signed wrap. */
        private Value batchSize(Batch batch, List<Instruction> body) {
            Value room = emit(body, BinaryOp.SUB, batch.high(), batch.low());
            if (!batch.inclusive()) room = emit(body, BinaryOp.SUB, room, constant(1));
            room = emit(body, BinaryOp.AND, room, constant(Integer.MAX_VALUE));
            Value extra = emit(body, BinaryOp.SDIV, room, batch.stride());
            return emit(body, BinaryOp.ADD, extra, constant(1));
        }

        /** Collapse i32 recurrences. The original entry check still guards zero trips. */
        boolean fastForward() {
            Test test = test();
            if (loop.blocks().size() != 2 || !(last(loop.header()) instanceof Branch branch)
                    || LoopOptimizer.headerValuesEscape(function, loop)) {
                return false;
            }
            long count = tripCount(test);
            UnitStride stride = unitStride(test);
            boolean exact = count >= 0 || stride != null && !stride.inclusive();
            for (Instruction i : loop.header().instructions()) {
                if (i instanceof Load load && local.contains(load.address())) continue;
                if (!(i instanceof Compare || i instanceof Cast || i instanceof Branch)) return false;
            }
            List<Instruction> first = new ArrayList<>();
            List<Linear> sums = new ArrayList<>();
            if (!collectSums(first, sums)) return false;
            Batch batch = exact ? null : batch(branch, sums, first);
            if (!exact && batch == null) return false;
            BasicBlock exit = branch.whenTrue() == latch ? branch.whenFalse() : branch.whenTrue();
            List<Instruction> body = latch.instructions();
            body.clear();
            if (!sums.isEmpty()) body.addAll(first);
            Value trips = constant((int) count);
            if (batch != null && !batch.stride().isConstant()) {
                // For a zero or wrong-way runtime step, perform exactly one iteration.
                // Keep the division behind the guard even if the loop never terminates.
                Value slot = function.allocate(Type.I32);
                BasicBlock many = function.block(), update = function.block();
                Value positive = function.temporary(Type.I1);
                body.add(new Store(constant(1), slot));
                body.add(new Compare(positive, Predicate.SGT, batch.stride(), constant(0)));
                body.add(new Branch(positive, many, update));
                Value size = batchSize(batch, many.instructions());
                many.add(new Store(size, slot));
                many.add(new Jump(update));
                body = update.instructions();
                trips = function.temporary(Type.I32);
                body.add(new Load(trips, slot));
            } else if (batch != null) {
                trips = batchSize(batch, body);
            } else if (count < 0 && (counters.size() > 1 || !sums.isEmpty())) {
                Value start = function.temporary(Type.I32);
                body.add(new Load(start, test.counter().address()));
                trips = function.temporary(Type.I32);
                body.add(test.counter().step() == 1 ? new Binary(trips, BinaryOp.SUB, test.bound(), start)
                        : new Binary(trips, BinaryOp.SUB, start, test.bound()));
            }
            Value triangle = null;
            for (Linear sum : sums) {
                // Sum(first + t * step, t = 0..n-1) = n * first + step * n * (n-1) / 2.
                Value total = emit(body, BinaryOp.MUL, trips, sum.first());
                if (sum.step() != 0) {
                    if (triangle == null) triangle = triangular(body, trips);
                    Value change = emit(body, BinaryOp.MUL, triangle, constant(sum.step()));
                    total = emit(body, BinaryOp.ADD, total, change);
                }
                Value old = function.temporary(Type.I32);
                body.add(new Load(old, sum.accumulator()));
                Value result = emit(body, BinaryOp.ADD, old, total);
                body.add(new Store(result, sum.accumulator()));
            }
            for (Counter counter : counters.values()) {
                if (exact && count < 0 && counter == test.counter()) {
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
            body.add(new Jump(exact ? exit : loop.header()));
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
