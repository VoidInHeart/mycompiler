package org.buaa.ir;

import java.util.ArrayDeque;
import java.util.ArrayList;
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
        ControlFlow cfg = new ControlFlow(function);
        List<NaturalLoop> loops = naturalLoops(cfg, function);
        if (loops.isEmpty()) return false;
        Set<Value> privateScalars = IrOps.privateScalars(function);
        boolean changed = false;
        // Inner-loop invariants can become candidates for hoisting out of an enclosing loop.
        for (NaturalLoop loop : loops) {
            if (loop.preheader() != null) changed |= hoist(cfg, loop, privateScalars);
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

    private static boolean hoist(ControlFlow cfg, NaturalLoop loop, Set<Value> privateScalars) {
        Set<Value> loopDefinitions = new HashSet<>();
        Set<Value> written = new HashSet<>();
        for (BasicBlock block : loop.blocks()) {
            for (Instruction instruction : block.instructions()) {
                if (instruction.result() != null) loopDefinitions.add(instruction.result());
                if (instruction instanceof Store store) written.add(store.address());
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
                if (!canSpeculate(instruction, privateScalars, written)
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

    private static boolean canSpeculate(Instruction instruction, Set<Value> privateScalars, Set<Value> written) {
        if (instruction instanceof Load load) {
            return privateScalars.contains(load.address()) && !written.contains(load.address());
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
