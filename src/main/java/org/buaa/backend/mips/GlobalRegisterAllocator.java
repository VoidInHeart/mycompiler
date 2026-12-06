package org.buaa.backend.mips;

import org.buaa.ir.ControlFlow;
import org.buaa.ir.IrOps;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.buaa.ir.Ir.*;

/** Function-wide linear scan over SSA values and the contents of nonescaping scalar stack slots. */
final class GlobalRegisterAllocator {
    private static final List<String> REGISTERS = List.of(
            "$t3", "$t4", "$t5", "$t6", "$t7", "$t9",
            "$s0", "$s1", "$s2", "$s3", "$s4", "$s5", "$s6", "$s7");
    private static final int FIRST_SAVED = REGISTERS.indexOf("$s0");

    private GlobalRegisterAllocator() { }

    static Map<Value, String> allocate(Function function) {
        Set<Value> slots = IrOps.privateScalars(function);
        Map<Value, Interval> intervals = new LinkedHashMap<>();
        for (Value parameter : function.parameters()) {
            Interval interval = new Interval();
            interval.include(0); // Every parameter is initialized in the prologue.
            intervals.put(parameter, interval);
        }
        for (BasicBlock block : function.blocks()) {
            for (Instruction instruction : block.instructions()) {
                Value result = instruction.result();
                if (result != null && (!(instruction instanceof Alloca) || slots.contains(result))) {
                    intervals.put(result, new Interval());
                }
            }
        }

        Map<BasicBlock, BlockLiveness> blocks = new LinkedHashMap<>();
        int position = 1;
        for (BasicBlock block : function.blocks()) {
            BlockLiveness live = new BlockLiveness();
            blocks.put(block, live);
            live.start = position++;
            for (Instruction instruction : block.instructions()) {
                // A dying operand can share the result's register once all operands have been read.
                for (Value operand : uses(instruction, slots)) {
                    Interval used = intervals.get(operand);
                    if (used != null) {
                        used.include(position);
                        used.reads++;
                        if (!live.defined.contains(used)) live.in.add(used);
                    }
                }
                position++;
                Interval defined = intervals.get(definition(instruction, slots));
                if (defined != null) {
                    defined.include(position);
                    live.defined.add(defined);
                }
                position++;
            }
            live.end = position++;
        }
        for (BasicBlock block : function.blocks()) {
            for (BasicBlock target : ControlFlow.targets(block)) {
                blocks.get(target).predecessors.add(blocks.get(block));
            }
        }
        propagateLiveness(blocks);
        for (BasicBlock block : function.blocks()) {
            BlockLiveness live = blocks.get(block);
            for (Interval interval : live.in) interval.include(live.start);
            for (Interval interval : live.out) interval.include(live.end);
            markAcrossCalls(block, live.out, intervals, slots);
        }
        return assign(intervals);
    }

    // A private scalar's address identifies its mutable contents. An alloca itself writes no value.
    private static List<Value> uses(Instruction instruction, Set<Value> slots) {
        if (instruction instanceof Store s && slots.contains(s.address())) return List.of(s.value());
        return IrOps.operands(instruction);
    }

    private static Value definition(Instruction instruction, Set<Value> slots) {
        if (instruction instanceof Alloca) return null;
        if (instruction instanceof Store s && slots.contains(s.address())) return s.address();
        return instruction.result();
    }

    private static final class BlockLiveness {
        final Set<Interval> defined = new HashSet<>();
        final Set<Interval> in = new HashSet<>();
        final Set<Interval> out = new HashSet<>();
        final List<BlockLiveness> predecessors = new ArrayList<>();
        int start;
        int end;
        boolean queued;
    }

    /** OUT[B] is the union of successor IN sets. Values propagate into IN[B] until locally killed. */
    private static void propagateLiveness(Map<BasicBlock, BlockLiveness> blocks) {
        var work = new ArrayDeque<BlockLiveness>();
        for (BlockLiveness block : blocks.values()) {
            if (!block.in.isEmpty()) {
                work.add(block);
                block.queued = true;
            }
        }
        while (!work.isEmpty()) {
            BlockLiveness block = work.remove();
            block.queued = false;
            for (BlockLiveness pred : block.predecessors) {
                boolean changed = false;
                for (Interval value : block.in) {
                    if (pred.out.add(value) && !pred.defined.contains(value)) changed |= pred.in.add(value);
                }
                if (changed && !pred.queued) {
                    pred.queued = true;
                    work.add(pred);
                }
            }
        }
    }

    private static void markAcrossCalls(BasicBlock block, Set<Interval> liveOut,
                                        Map<Value, Interval> intervals, Set<Value> slots) {
        List<Instruction> instructions = block.instructions();
        if (instructions.stream().noneMatch(Call.class::isInstance)) return;
        Set<Interval> live = new HashSet<>(liveOut);
        for (int i = instructions.size() - 1; i >= 0; i--) {
            Instruction instruction = instructions.get(i);
            live.remove(intervals.get(definition(instruction, slots)));
            if (instruction instanceof Call) {
                // The call result starts after the clobber. Argument-only uses end before it.
                for (Interval interval : live) interval.acrossCall = true;
                live.clear(); // Each interval needs marking only once.
            }
            for (Value operand : uses(instruction, slots)) {
                Interval interval = intervals.get(operand);
                if (interval != null && !interval.acrossCall) live.add(interval);
            }
        }
    }

    private static final class Interval {
        int start = Integer.MAX_VALUE;
        int end = -1;
        int reads;
        int register = -1;
        boolean acrossCall;

        void include(int position) {
            start = Math.min(start, position);
            end = Math.max(end, position);
        }

        boolean cheaperToSpillThan(Interval other) {
            return reads < other.reads || reads == other.reads && end > other.end;
        }
    }

    private static Map<Value, String> assign(Map<Value, Interval> intervals) {
        var sorted = new ArrayList<>(intervals.values());
        sorted.removeIf(interval -> interval.reads == 0);
        sorted.sort(Comparator.comparingInt((Interval i) -> i.start).thenComparingInt(i -> i.end));
        Interval[] active = new Interval[REGISTERS.size()];
        for (Interval interval : sorted) {
            int first = interval.acrossCall ? FIRST_SAVED : 0;
            Interval spill = interval;
            for (int r = first; r < active.length; r++) {
                Interval owner = active[r];
                if (owner == null || owner.end < interval.start) {
                    interval.register = r;
                    break;
                }
                if (owner.cheaperToSpillThan(spill)) spill = owner;
            }
            if (interval.register < 0 && spill != interval) {
                interval.register = spill.register;
                spill.register = -1;
            }
            if (interval.register >= 0) active[interval.register] = interval;
        }
        Map<Value, String> result = new LinkedHashMap<>();
        intervals.forEach((value, interval) -> {
            if (interval.register >= 0) result.put(value, REGISTERS.get(interval.register));
        });
        return result;
    }
}
