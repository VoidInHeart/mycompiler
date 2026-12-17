package org.buaa.ir;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.buaa.ir.Ir.*;

/** Loop transformations on the memory-based IR, before instruction selection. */
final class LoopOptimizer {
    private LoopOptimizer() { }

    private static final int MAX_TRIPS = 8;
    private static final int MAX_CLONED_INSTRUCTIONS = 128;

    record NaturalLoop(BasicBlock header, Set<BasicBlock> blocks, BasicBlock preheader,
                       Set<BasicBlock> latches) { }

    private record SimpleLoop(BasicBlock body, BasicBlock exit) { }

    static boolean run(Function function) {
        return run(function, FunctionEffects.UNKNOWN);
    }

    static boolean run(Function function, FunctionEffects effects) {
        ControlFlow cfg = new ControlFlow(function);
        List<NaturalLoop> loops = naturalLoops(cfg, function);
        if (loops.isEmpty()) return false;
        Set<Value> privateScalars = IrOps.privateScalars(function);
        boolean changed = false;
        // Inner-loop invariants can become candidates for hoisting out of an enclosing loop.
        for (NaturalLoop loop : loops) {
            if (loop.preheader() != null) changed |= hoist(cfg, loop, privateScalars, effects);
        }
        for (NaturalLoop loop : loops) changed |= unroll(function, loop);
        return changed;
    }

    /** Group proven iterations after strength reduction has optimized one iteration's body. */
    static boolean unrollGroups(Function function) {
        boolean changed = false;
        for (NaturalLoop loop : naturalLoops(new ControlFlow(function), function)) {
            SimpleLoop shape = simpleLoop(loop);
            if (shape == null) continue;
            var trips = InductionOptimizer.smallTripCount(function, loop, Integer.MAX_VALUE);
            if (trips.isEmpty() || trips.getAsInt() <= MAX_TRIPS) continue;
            List<Instruction> header = straightLine(loop.header());
            List<Instruction> body = straightLine(shape.body());
            long cost = (long) header.size() + body.size();
            int factor = 4;
            while (factor > 1 && (trips.getAsInt() % factor != 0
                    || (factor - 1) * cost > MAX_CLONED_INSTRUCTIONS)) factor--;
            if (factor == 1) continue;

            List<Instruction> appended = new ArrayList<>();
            for (int i = 1; i < factor; i++) {
                Map<Value, Value> names = new HashMap<>();
                // Intermediate checks are known to pass. Their loads, calls and any other
                // header computations still execute in order before the corresponding body.
                copy(function, header, names, appended);
                copy(function, body, names, appended);
            }
            List<Instruction> instructions = shape.body().instructions();
            instructions.addAll(instructions.size() - 1, appended);
            changed = true;
        }
        return changed;
    }

    /** Last loop pass: latch tests avoid an unconditional jump on every iteration.
     * Keep the original header for zero trips, and for the tail of a grouped loop. */
    static boolean optimizeBackedges(Function function) {
        boolean changed = false;
        for (NaturalLoop loop : naturalLoops(new ControlFlow(function), function)) {
            SimpleLoop shape = simpleLoop(loop);
            if (shape == null || straightLine(loop.header()).size() > 12 || headerValuesEscape(function, loop)) {
                continue;
            }
            BasicBlock body = shape.body();
            List<Instruction> iteration = straightLine(body);
            if (iteration.size() <= 20 && iteration.stream().noneMatch(i -> i instanceof Call)) {
                var stride = InductionOptimizer.unitStride(function, loop);
                if (stride != null && straightLine(loop.header()).stream().allMatch(i ->
                        i instanceof Compare || i instanceof Cast
                                || i instanceof Load load && load.address().equals(stride.address()))) {
                    groupDynamic(function, loop, shape, stride);
                }
            }
            // Repeat the whole test, including any input or other effects, once after each body.
            List<Instruction> code = body.instructions();
            code.remove(code.size() - 1);
            copy(function, loop.header().instructions(), new HashMap<>(), code);
            changed = true;
        }
        return changed;
    }

    private static void groupDynamic(Function function, NaturalLoop loop, SimpleLoop shape,
                                     InductionOptimizer.UnitStride stride) {
        List<Instruction> iteration = straightLine(shape.body());
        int overhead = 8 + straightLine(loop.header()).size();
        int factor = iteration.size() * 8 + overhead <= MAX_CLONED_INSTRUCTIONS ? 8 : 4;
        BasicBlock setup = function.block();
        BasicBlock group = function.block();
        List<BasicBlock> order = function.blocks();
        Collections.rotate(order.subList(order.indexOf(loop.header()), order.size()), 2);

        // Only take the unsigned difference once the signed entry test has passed.
        // In particular, a negative length must never turn into billions of iterations.
        BasicBlock entry = loop.preheader();
        entry.instructions().remove(entry.instructions().size() - 1);
        Value start = function.temporary(Type.I32), taken = function.temporary(Type.I1);
        entry.add(new Load(start, stride.address()));
        entry.add(new Compare(taken, stride.predicate(), start, stride.bound()));
        entry.add(new Branch(taken, setup, shape.exit()));

        // For <= or >= the iteration at the bound belongs to the original tail.
        // Do not adjust a signed endpoint by one, which could skip that iteration.
        Value distance = function.temporary(Type.I32), tail = function.temporary(Type.I32);
        Value end = function.temporary(Type.I32), skip = function.temporary(Type.I1);
        setup.add(stride.ascending() ? new Binary(distance, BinaryOp.SUB, stride.bound(), start)
                : new Binary(distance, BinaryOp.SUB, start, stride.bound()));
        setup.add(new Binary(tail, BinaryOp.AND, distance, Value.constant(Type.I32, factor - 1)));
        setup.add(new Binary(end, stride.ascending() ? BinaryOp.SUB : BinaryOp.ADD, stride.bound(), tail));
        setup.add(new Compare(skip, Predicate.EQ, start, end));
        setup.add(new Branch(skip, loop.header(), group));
        for (int n = 0; n < factor; n++) copy(function, iteration, new HashMap<>(), group.instructions());
        Value index = function.temporary(Type.I32), more = function.temporary(Type.I1);
        group.add(new Load(index, stride.address()));
        group.add(new Compare(more, Predicate.NE, index, end));
        group.add(new Branch(more, group, loop.header()));
    }

    static List<NaturalLoop> naturalLoops(ControlFlow cfg, Function function) {
        Set<BasicBlock> reachable = cfg.reachable();
        Map<BasicBlock, Set<BasicBlock>> backEdges = new LinkedHashMap<>();
        for (BasicBlock block : function.blocks()) {
            if (!reachable.contains(block)) continue;
            for (BasicBlock target : cfg.successors(block)) {
                if (cfg.dominates(target, block)) {
                    backEdges.computeIfAbsent(target, ignored -> new LinkedHashSet<>()).add(block);
                }
            }
        }
        List<NaturalLoop> loops = new ArrayList<>();
        for (var edge : backEdges.entrySet()) {
            BasicBlock header = edge.getKey();
            Set<BasicBlock> blocks = new LinkedHashSet<>();
            blocks.add(header);
            var pending = new ArrayDeque<>(edge.getValue());
            while (!pending.isEmpty()) {
                BasicBlock block = pending.pop();
                if (!blocks.add(block)) continue;
                for (BasicBlock pred : cfg.predecessors(block)) {
                    if (reachable.contains(pred)) pending.push(pred);
                }
            }
            List<BasicBlock> outside = cfg.predecessors(header).stream()
                    .filter(b -> reachable.contains(b) && !blocks.contains(b)).toList();
            BasicBlock preheader = outside.size() == 1 && last(outside.get(0)) instanceof Jump
                    ? outside.get(0) : null;
            loops.add(new NaturalLoop(header, blocks, preheader, edge.getValue()));
        }
        loops.sort(Comparator.comparingInt(loop -> loop.blocks().size()));
        return loops;
    }

    private static Set<Value> writes(NaturalLoop loop, FunctionEffects effects) {
        Set<Value> written = new HashSet<>();
        for (BasicBlock block : loop.blocks()) {
            for (Instruction i : block.instructions()) {
                if (i instanceof Store store) written.add(store.address());
                if (i instanceof Call call) written.addAll(effects.writes(call));
            }
        }
        return written;
    }

    private static boolean hoist(ControlFlow cfg, NaturalLoop loop, Set<Value> privateScalars,
                                 FunctionEffects effects) {
        Set<Value> loopDefinitions = new HashSet<>();
        Set<Value> written = writes(loop, effects);
        for (BasicBlock block : loop.blocks()) {
            for (Instruction instruction : block.instructions()) {
                if (instruction.result() != null) loopDefinitions.add(instruction.result());
            }
        }
        // Visit a dominator before its uses. Removing an invariant result from loopDefinitions
        // immediately makes dependent expressions eligible in the same traversal.
        List<Instruction> moved = new ArrayList<>();
        Set<BasicBlock> visited = new HashSet<>();
        var pending = new ArrayDeque<BasicBlock>();
        pending.add(loop.header());
        while (!pending.isEmpty()) {
            BasicBlock block = pending.remove();
            if (!visited.add(block)) continue;
            block.instructions().removeIf(instruction -> {
                if (!canSpeculate(instruction, privateScalars, written, effects)
                        || IrOps.operands(instruction).stream().anyMatch(loopDefinitions::contains)) return false;
                moved.add(instruction);
                loopDefinitions.remove(instruction.result());
                return true;
            });
            for (BasicBlock successor : cfg.successors(block)) {
                if (loop.blocks().contains(successor)) pending.add(successor);
            }
        }
        List<Instruction> entry = loop.preheader().instructions();
        entry.addAll(entry.size() - 1, moved);
        return !moved.isEmpty();
    }

    private static boolean canSpeculate(Instruction instruction, Set<Value> privateScalars, Set<Value> written,
                                        FunctionEffects effects) {
        if (instruction instanceof Load load) {
            return (privateScalars.contains(load.address()) || effects.scalar(load.address()))
                    && !written.contains(load.address());
        }
        if (instruction instanceof Binary binary) {
            if (binary.operation() == BinaryOp.SDIV || binary.operation() == BinaryOp.SREM) {
                // Both division by zero and MIN_VALUE / -1 are unsafe on a speculative path.
                Value divisor = binary.right();
                return divisor.isConstant() && !divisor.equals(Value.constant(divisor.type(), 0))
                        && !divisor.equals(Value.constant(divisor.type(), -1));
            }
            return true;
        }
        return instruction instanceof Compare || instruction instanceof Cast || instruction instanceof Gep;
    }

    /** A read-only call can still trap or diverge. Run it only on the first taken edge of a while loop. */
    static boolean hoistCalls(Function function, FunctionEffects effects) {
        boolean changed = false;
        Set<Value> slots = IrOps.privateScalars(function);
        for (NaturalLoop loop : naturalLoops(new ControlFlow(function), function)) {
            SimpleLoop shape = simpleLoop(loop);
            if (shape == null) continue;
            Set<Value> local = new HashSet<>();
            for (BasicBlock block : loop.blocks()) {
                for (Instruction i : block.instructions()) if (i.result() != null) local.add(i.result());
            }
            Set<Value> written = writes(loop, effects);
            List<Instruction> moved = new ArrayList<>();
            for (Instruction i : straightLine(shape.body())) {
                if (i instanceof Call call) {
                    if (call.result() == null || !effects.invariant(call, written)
                            || call.arguments().stream().anyMatch(local::contains)) break;
                    moved.add(call);
                    local.remove(call.result());
                } else if (i instanceof Store s && !slots.contains(s.address())
                        || i instanceof Binary b && !canSpeculate(b, slots, written, effects)) {
                    break; // Never move a potentially non-returning call past an observable effect or division.
                }
            }
            if (moved.isEmpty()) continue;
            // The first check is cloned. The original checks all later iterations. Avoid a phi
            // at the body or exit if some other block needs a value computed by the check.
            if (headerValuesEscape(function, loop)) continue;
            BasicBlock once = function.block();
            once.instructions().addAll(moved);
            once.add(new Jump(shape.body()));
            shape.body().instructions().removeAll(moved);
            List<Instruction> first = loop.preheader().instructions();
            first.remove(first.size() - 1);
            Map<Value, Value> names = new HashMap<>();
            copy(function, straightLine(loop.header()), names, first);
            Branch test = (Branch) substitute(last(loop.header()), names);
            first.add(test.whenTrue() == shape.body()
                    ? new Branch(test.condition(), once, shape.exit())
                    : new Branch(test.condition(), shape.exit(), once));
            changed = true;
        }
        return changed;
    }

    static boolean headerValuesEscape(Function function, NaturalLoop loop) {
        Set<Value> headerValues = new HashSet<>();
        for (Instruction i : straightLine(loop.header())) if (i.result() != null) headerValues.add(i.result());
        return function.blocks().stream().filter(b -> b != loop.header())
                .flatMap(b -> b.instructions().stream()).flatMap(i -> IrOps.operands(i).stream())
                .anyMatch(headerValues::contains);
    }

    private static SimpleLoop simpleLoop(NaturalLoop loop) {
        if (loop.preheader() == null || loop.blocks().size() != 2 || loop.latches().size() != 1
                || !(last(loop.header()) instanceof Branch branch)) return null;
        BasicBlock body = loop.latches().iterator().next();
        if (!(last(body) instanceof Jump jump) || jump.target() != loop.header()) return null;
        BasicBlock exit = branch.whenTrue() == body ? branch.whenFalse() : branch.whenTrue();
        if (loop.blocks().contains(exit) || branch.whenTrue() != body && branch.whenFalse() != body) return null;
        return new SimpleLoop(body, exit);
    }

    private static boolean unroll(Function function, NaturalLoop loop) {
        SimpleLoop shape = simpleLoop(loop);
        if (shape == null) return false;
        var trips = InductionOptimizer.smallTripCount(function, loop, MAX_TRIPS);
        if (trips.isEmpty()) return false;

        BasicBlock body = shape.body();
        List<Instruction> header = straightLine(loop.header());
        List<Instruction> iteration = straightLine(body);
        int count = trips.getAsInt();
        long growth = (long) count * header.size() + (long) Math.max(0, count - 1) * iteration.size();
        if (growth > MAX_CLONED_INSTRUCTIONS) return false;
        if (count != 0) {
            List<Instruction> expanded = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Map<Value, Value> names = new HashMap<>();
                copy(function, header, names, expanded);
                if (i == count - 1) {
                    // Keep the last body's definitions and the final header's live-out values.
                    for (Instruction instruction : iteration) expanded.add(substitute(instruction, names));
                } else {
                    copy(function, iteration, names, expanded);
                }
            }
            expanded.add(new Jump(loop.header()));
            body.instructions().clear();
            body.instructions().addAll(expanded);
            replaceTerminator(loop.preheader(), new Jump(body));
        }
        // The final failed check still executes any instructions in the original header.
        replaceTerminator(loop.header(), new Jump(shape.exit()));
        return true;
    }

    private static void copy(Function function, List<Instruction> source, Map<Value, Value> names,
                             List<Instruction> output) {
        for (Instruction instruction : source) {
            Instruction clone = substitute(instruction, names);
            if (instruction.result() != null) {
                Value fresh = function.temporary(instruction.result().type());
                clone = IrOps.withResult(clone, fresh);
                names.put(instruction.result(), fresh);
            }
            output.add(clone);
        }
    }

    private static Instruction substitute(Instruction instruction, Map<Value, Value> names) {
        return IrOps.rewrite(instruction, value -> names.getOrDefault(value, value));
    }

    private static List<Instruction> straightLine(BasicBlock block) {
        return block.instructions().subList(0, block.instructions().size() - 1);
    }

    private static Instruction last(BasicBlock block) {
        return block.instructions().get(block.instructions().size() - 1);
    }

    private static void replaceTerminator(BasicBlock block, Instruction terminator) {
        block.instructions().set(block.instructions().size() - 1, terminator);
    }
}
