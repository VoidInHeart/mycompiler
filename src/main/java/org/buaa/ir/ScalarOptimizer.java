package org.buaa.ir;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.buaa.ir.Ir.*;

/** Scalar simplification on SSA temporaries and explicit memory, within one function. */
final class ScalarOptimizer {
    private ScalarOptimizer() { }

    static boolean run(Function function) {
        return run(function, Map.of());
    }

    static boolean run(Function function, Map<Value, Value> globalConstants) {
        return run(function, globalConstants, FunctionEffects.UNKNOWN);
    }

    static boolean run(Function function, Map<Value, Value> globalConstants, FunctionEffects effects) {
        if (function.blocks().isEmpty()) return false;
        boolean anyChange = false;
        boolean changed;
        do {
            ControlFlow cfg = new ControlFlow(function);
            changed = function.blocks().removeIf(block -> !cfg.reachable().contains(block));
            Set<Value> slots = IrOps.privateScalars(function);
            Map<BasicBlock, Map<Value, Value>> incoming = memoryFacts(function, cfg, slots, effects);
            changed |= simplify(function, cfg, slots, globalConstants, incoming, effects);
            changed |= removeUnusedResults(function, slots);
            // Folding a conditional drops edges. The old graph safely overestimates liveness.
            changed |= removeDeadStores(function, cfg, slots);
            anyChange |= changed;
        } while (changed);
        return anyChange;
    }

    /** A fact means that this exact address contains this SSA value on every incoming path. */
    private static Map<BasicBlock, Map<Value, Value>> memoryFacts(Function function, ControlFlow cfg,
                                                                  Set<Value> slots, FunctionEffects effects) {
        Map<BasicBlock, Map<Value, Value>> incoming = new HashMap<>(), outgoing = new HashMap<>();
        BasicBlock entry = function.blocks().get(0);
        ArrayDeque<BasicBlock> pending = new ArrayDeque<>();
        Set<BasicBlock> queued = new HashSet<>();
        pending.add(entry);
        queued.add(entry);
        while (!pending.isEmpty()) {
            BasicBlock block = pending.remove();
            queued.remove(block);
            Map<Value, Value> facts = null;
            if (block != entry) {
                for (BasicBlock pred : cfg.predecessors(block)) {
                    Map<Value, Value> fromPred = outgoing.get(pred);
                    if (fromPred == null) continue; // Unvisited edge is the lattice top.
                    if (facts == null) facts = new HashMap<>(fromPred);
                    else facts.entrySet().removeIf(e -> !e.getValue().equals(fromPred.get(e.getKey())));
                }
            }
            if (facts == null) facts = new HashMap<>();
            incoming.put(block, Map.copyOf(facts));
            for (Instruction instruction : block.instructions()) updateMemory(facts, instruction, slots, effects);
            Map<Value, Value> previous = outgoing.get(block);
            // When a new edge invalidates a known value, a load can instead name its own SSA
            // result. Keep only surviving equalities, so cyclic paths can discard facts only.
            if (previous != null) facts.entrySet().removeIf(e -> !e.getValue().equals(previous.get(e.getKey())));
            if (!facts.equals(outgoing.put(block, facts))) {
                for (BasicBlock succ : cfg.successors(block)) if (queued.add(succ)) pending.add(succ);
            }
        }
        return incoming;
    }

    private static void updateMemory(Map<Value, Value> facts, Instruction instruction, Set<Value> slots,
                                     FunctionEffects effects) {
        if (instruction instanceof Store store) {
            if (!slots.contains(store.address()) && !effects.scalar(store.address())) {
                facts.keySet().removeIf(a -> !slots.contains(a) && !effects.scalar(a));
            }
            facts.put(store.address(), store.value());
        } else if (instruction instanceof Call call) {
            if (!effects.reusable(call)) {
                Set<Value> writes = effects.writes(call);
                facts.keySet().removeIf(a -> !slots.contains(a) && (!effects.scalar(a) || writes.contains(a)));
            }
        } else if (instruction instanceof Load load) {
            facts.putIfAbsent(load.address(), load.result());
        }
    }

    private record Expression(Object operation, Type type, List<Value> operands) { }
    private record Visit(BasicBlock block, List<Expression> leaving) { }

    /** A dominator-tree scope makes an expression available only where its definition executes first. */
    private static boolean simplify(Function function, ControlFlow cfg, Set<Value> slots,
                                    Map<Value, Value> constants, Map<BasicBlock, Map<Value, Value>> incoming,
                                    FunctionEffects effects) {
        Map<Value, Value> replacements = new HashMap<>();
        Map<Value, Instruction> defs = new HashMap<>();
        Map<Expression, Value> expressions = new HashMap<>();
        ArrayDeque<Visit> pending = new ArrayDeque<>();
        pending.push(new Visit(function.blocks().get(0), null));
        boolean changed = false;
        while (!pending.isEmpty()) {
            Visit visit = pending.pop();
            if (visit.leaving() != null) {
                visit.leaving().forEach(expressions::remove);
                continue;
            }
            BasicBlock block = visit.block();
            Map<Value, Value> memory = new HashMap<>(incoming.get(block));
            Map<Value, Binary> remainders = new HashMap<>();
            List<Expression> introduced = new ArrayList<>();
            List<Instruction> rewritten = new ArrayList<>(block.instructions().size());
            for (Instruction original : block.instructions()) {
                Instruction instruction = IrOps.rewrite(original, v -> replacements.getOrDefault(v, v));
                if (instruction instanceof Binary b) instruction = combineOffsets(b, defs);
                if (instruction instanceof Compare c) instruction = remainderTest(function, c, remainders, rewritten);
                Value equivalent = fold(instruction, defs);
                if (instruction instanceof Load load) {
                    equivalent = constants.getOrDefault(load.address(), memory.get(load.address()));
                    if (equivalent != null) equivalent = replacements.getOrDefault(equivalent, equivalent);
                }
                if (equivalent == null && instruction instanceof Binary binary) {
                    if (binary.operation() == BinaryOp.SREM) remainders.put(binary.result(), binary);
                    instruction = reduceStrength(function, binary, defs, rewritten);
                }
                Expression key = expression(instruction, effects);
                if (equivalent == null && key != null) {
                    equivalent = expressions.putIfAbsent(key, instruction.result());
                    if (equivalent == null) introduced.add(key);
                }
                if (equivalent != null) {
                    replacements.put(instruction.result(), equivalent);
                    changed = true;
                } else {
                    if (instruction instanceof Branch branch) {
                        if (branch.whenTrue() == branch.whenFalse()) instruction = new Jump(branch.whenTrue());
                        else if (branch.condition().isConstant()) {
                            instruction = new Jump(number(branch.condition()) != 0 ? branch.whenTrue() : branch.whenFalse());
                        }
                    }
                    updateMemory(memory, instruction, slots, effects);
                    if (instruction.result() != null) defs.put(instruction.result(), instruction);
                    rewritten.add(instruction);
                    changed |= !instruction.equals(original);
                }
            }
            block.instructions().clear();
            block.instructions().addAll(rewritten);
            pending.push(new Visit(block, introduced));
            for (BasicBlock child : cfg.dominatorChildren(block)) pending.push(new Visit(child, null));
        }
        return changed;
    }

    private static Expression expression(Instruction instruction, FunctionEffects effects) {
        if (instruction instanceof Binary b) {
            return key(b.operation(), b.result().type(), b.left(), b.right(),
                    b.operation() == BinaryOp.ADD || b.operation() == BinaryOp.MUL || b.operation() == BinaryOp.AND);
        }
        if (instruction instanceof Compare c) {
            return key(c.predicate(), c.result().type(), c.left(), c.right(),
                    c.predicate() == Predicate.EQ || c.predicate() == Predicate.NE);
        }
        if (instruction instanceof Cast c) return new Expression(c.operation(), c.result().type(), List.of(c.operand()));
        if (instruction instanceof Gep g) return new Expression(Gep.class, g.result().type(), List.of(g.base(), g.index()));
        if (instruction instanceof Call c && c.result() != null && effects.reusable(c)) {
            return new Expression(c.callee(), c.result().type(), c.arguments());
        }
        return null;
    }

    private static Expression key(Object operation, Type type, Value left, Value right, boolean commutative) {
        return commutative && left.name().compareTo(right.name()) > 0
                ? new Expression(operation, type, List.of(right, left)) : new Expression(operation, type, List.of(left, right));
    }

    private record Offset(Value base, int constant) { }

    /** In unflagged LLVM integer arithmetic, regrouping adds and subtracts wraps at the same width. */
    private static Binary combineOffsets(Binary outer, Map<Value, Instruction> defs) {
        Offset end = offset(outer);
        if (end == null || !(defs.get(end.base()) instanceof Binary inner)) return outer;
        Offset start = offset(inner);
        if (start == null) return outer;
        Value constant = Value.constant(outer.result().type(), start.constant() + end.constant());
        return new Binary(outer.result(), BinaryOp.ADD, start.base(), constant);
    }

    private static Offset offset(Binary b) {
        if (b.operation() == BinaryOp.ADD) {
            if (b.right().isConstant()) return new Offset(b.left(), number(b.right()));
            if (b.left().isConstant()) return new Offset(b.right(), number(b.left()));
        }
        if (b.operation() == BinaryOp.SUB && b.right().isConstant()) {
            return new Offset(b.left(), -number(b.right()));
        }
        return null;
    }

    private static Value fold(Instruction instruction, Map<Value, Instruction> defs) {
        if (instruction instanceof Binary b) return foldBinary(b);
        if (instruction instanceof Cast c) {
            if (c.operand().isConstant()) return Value.constant(c.result().type(), number(c.operand()));
            if (c.operation() == CastOp.TRUNC && defs.get(c.operand()) instanceof Cast inner
                    && inner.operation() == CastOp.ZEXT && inner.operand().type().equals(c.result().type())) {
                return inner.operand();
            }
        }
        if (instruction instanceof Compare c) {
            if (c.left().isConstant() && c.right().isConstant()) {
                int x = signed(c.left()), y = signed(c.right());
                boolean result = switch (c.predicate()) {
                    case EQ -> x == y;
                    case NE -> x != y;
                    case SGT -> x > y;
                    case SGE -> x >= y;
                    case SLT -> x < y;
                    case SLE -> x <= y;
                };
                return Value.constant(Type.I1, result ? 1 : 0);
            }
            if (c.left().equals(c.right())) {
                boolean result = c.predicate() == Predicate.EQ || c.predicate() == Predicate.SGE
                        || c.predicate() == Predicate.SLE;
                return Value.constant(Type.I1, result ? 1 : 0);
            }
            if (c.predicate() == Predicate.NE && is(c.right(), 0) && defs.get(c.left()) instanceof Cast cast
                    && cast.operation() == CastOp.ZEXT && cast.operand().type().equals(Type.I1)) return cast.operand();
        }
        return null;
    }

    private static Value foldBinary(Binary b) {
        Value left = b.left(), right = b.right();
        Type type = b.result().type();
        if (left.isConstant() && right.isConstant()) {
            int x = signed(left), y = signed(right);
            int width = width(type);
            if ((b.operation() == BinaryOp.SDIV || b.operation() == BinaryOp.SREM)
                    && (y == 0 || (x == -(1L << (width - 1)) && y == -1))) return null;
            if ((b.operation() == BinaryOp.SHL || b.operation() == BinaryOp.ASHR || b.operation() == BinaryOp.LSHR)
                    && (number(right) < 0 || number(right) >= width)) return null;
            int result = switch (b.operation()) {
                case ADD -> x + y;
                case SUB -> x - y;
                case MUL -> x * y;
                case SDIV -> x / y;
                case SREM -> x % y;
                case SHL -> x << number(right);
                case ASHR -> x >> number(right);
                case LSHR -> number(left) >>> number(right);
                case AND -> x & y;
            };
            return Value.constant(type, result);
        }
        return switch (b.operation()) {
            case ADD -> is(left, 0) ? right : is(right, 0) ? left : null;
            case SUB -> left.equals(right) ? Value.constant(type, 0) : is(right, 0) ? left : null;
            case MUL -> {
                if (is(left, 0) || is(right, 0)) yield Value.constant(type, 0);
                yield is(left, 1) ? right : is(right, 1) ? left : null;
            }
            case SDIV -> right.isConstant() && signed(right) == 1 ? left : null;
            case SREM -> right.isConstant() && signed(right) == 1 ? Value.constant(type, 0) : null;
            case SHL, ASHR, LSHR -> is(right, 0) ? left : null;
            case AND -> {
                if (is(left, 0) || is(right, 0)) yield Value.constant(type, 0);
                yield left.equals(right) ? left : null;
            }
        };
    }

    /** Equality against x % 2^k only needs the low k bits and, for a nonzero residue, the sign. */
    private static Compare remainderTest(Function function, Compare c, Map<Value, Binary> remainders,
                                         List<Instruction> before) {
        if (c.predicate() != Predicate.EQ && c.predicate() != Predicate.NE) return c;
        Value residue = c.left().isConstant() ? c.left() : c.right();
        if (!residue.isConstant()) return c;
        Binary rem = remainders.get(c.left().isConstant() ? c.right() : c.left());
        if (rem == null || !rem.result().type().equals(Type.I32) || !rem.right().isConstant()) return c;
        int divisor = number(rem.right()), expected = number(residue);
        if (divisor <= 1 || Integer.bitCount(divisor) != 1 || expected <= -divisor || expected >= divisor) return c;
        int mask = (divisor - 1) | (expected == 0 ? 0 : Integer.MIN_VALUE);
        Value masked = function.temporary(Type.I32);
        before.add(new Binary(masked, BinaryOp.AND, rem.left(), Value.constant(Type.I32, mask)));
        return new Compare(c.result(), c.predicate(), masked, Value.constant(Type.I32, expected & mask));
    }

    private static Binary reduceStrength(Function function, Binary b, Map<Value, Instruction> defs,
                                         List<Instruction> before) {
        if (b.operation() == BinaryOp.SDIV || b.operation() == BinaryOp.SREM) {
            return reduceDivision(function, b, defs, before);
        }
        if (b.operation() != BinaryOp.MUL) return b;
        Value constant = b.left().isConstant() ? b.left() : b.right();
        if (!constant.isConstant()) return b;
        Value other = constant == b.left() ? b.right() : b.left();
        int factor = number(constant);
        Type type = b.result().type();
        if (factor == -1) return new Binary(b.result(), BinaryOp.SUB, Value.constant(type, 0), other);
        if (Integer.bitCount(factor) != 1) return b;
        int shift = Integer.numberOfTrailingZeros(factor);
        return new Binary(b.result(), BinaryOp.SHL, other, Value.constant(type, shift));
    }

    private static Binary reduceDivision(Function function, Binary b, Map<Value, Instruction> defs,
                                         List<Instruction> before) {
        if (!b.right().isConstant()) return b;
        int divisor = signed(b.right());
        if (divisor <= 1 || Integer.bitCount(divisor) != 1) return b;
        Value x = b.left();
        Type type = x.type();
        int shift = Integer.numberOfTrailingZeros(divisor);
        Value bits = Value.constant(type, shift), mask = Value.constant(type, divisor - 1);
        boolean remainder = b.operation() == BinaryOp.SREM;
        if (nonnegative(defs.get(x))) {
            return new Binary(b.result(), remainder ? BinaryOp.AND : BinaryOp.LSHR, x, remainder ? mask : bits);
        }
        // Arithmetic right shift rounds negative inputs down. Adding divisor - 1 to negative
        // dividends first gives truncation toward zero. The same bias corrects their remainder.
        int width = width(type);
        Value sign = x;
        if (shift != 1) sign = emit(function, before, BinaryOp.ASHR, x, Value.constant(type, width - 1));
        Value bias = emit(function, before, BinaryOp.LSHR, sign, Value.constant(type, width - shift));
        Value adjusted = emit(function, before, BinaryOp.ADD, x, bias);
        if (!remainder) return new Binary(b.result(), BinaryOp.ASHR, adjusted, bits);
        Value low = emit(function, before, BinaryOp.AND, adjusted, mask);
        return new Binary(b.result(), BinaryOp.SUB, low, bias);
    }

    private static boolean nonnegative(Instruction definition) {
        if (definition instanceof Cast c) return c.operation() == CastOp.ZEXT;
        if (!(definition instanceof Binary b)) return false;
        if (b.operation() == BinaryOp.LSHR && b.right().isConstant()) {
            int count = number(b.right());
            return count > 0 && count < width(b.result().type());
        }
        return b.operation() == BinaryOp.AND && (b.left().isConstant() && signed(b.left()) >= 0
                || b.right().isConstant() && signed(b.right()) >= 0);
    }

    private static Value emit(Function function, List<Instruction> before, BinaryOp operation, Value x, Value y) {
        Value result = function.temporary(x.type());
        before.add(new Binary(result, operation, x, y));
        return result;
    }

    private static boolean is(Value value, int number) {
        return value.isConstant() && number(value) == number;
    }

    private static int number(Value value) { return Integer.parseInt(value.name()); }

    private static int width(Type type) {
        return switch (type.kind()) {
            case I1 -> 1;
            case I8 -> 8;
            case I32 -> 32;
            default -> throw new IllegalArgumentException("Expected integer operand: " + type);
        };
    }

    private static int signed(Value value) {
        int shift = Integer.SIZE - width(value.type());
        return number(value) << shift >> shift;
    }

    /** Follow private stores only when their slot is read by an observable computation.
     * This also collects dead cycles such as a counter whose only use is its own increment. */
    private static boolean removeUnusedResults(Function function, Set<Value> slots) {
        Map<Value, Instruction> defs = new HashMap<>();
        Map<Value, List<Value>> stored = new HashMap<>();
        ArrayDeque<Value> pending = new ArrayDeque<>();
        Set<Value> needed = new HashSet<>();
        for (BasicBlock block : function.blocks()) {
            for (Instruction instruction : block.instructions()) {
                if (instruction.result() != null) defs.put(instruction.result(), instruction);
                if (instruction instanceof Store s && slots.contains(s.address())) {
                    stored.computeIfAbsent(s.address(), ignored -> new ArrayList<>()).add(s.value());
                } else if (effectful(instruction)) pending.addAll(IrOps.operands(instruction));
            }
        }
        while (!pending.isEmpty()) {
            Value value = pending.remove();
            if (!needed.add(value)) continue;
            Instruction definition = defs.get(value);
            if (definition != null) pending.addAll(IrOps.operands(definition));
            if (stored.containsKey(value)) pending.addAll(stored.get(value));
        }
        boolean changed = false;
        for (BasicBlock block : function.blocks()) {
            changed |= block.instructions().removeIf(i -> {
                if (i instanceof Store s && slots.contains(s.address())) return !needed.contains(s.address());
                return !effectful(i) && !needed.contains(i.result());
            });
        }
        return changed;
    }

    private static boolean effectful(Instruction instruction) {
        return instruction.terminator() || instruction instanceof Store || instruction instanceof Call;
    }

    private static boolean removeDeadStores(Function function, ControlFlow cfg, Set<Value> slots) {
        if (slots.isEmpty()) return false;
        Map<BasicBlock, Set<Value>> uses = new HashMap<>(), kills = new HashMap<>(), liveIn = new HashMap<>();
        for (BasicBlock block : function.blocks()) {
            Set<Value> read = new HashSet<>(), written = new HashSet<>();
            for (Instruction instruction : block.instructions()) {
                if (instruction instanceof Load l && slots.contains(l.address()) && !written.contains(l.address())) {
                    read.add(l.address());
                } else if (instruction instanceof Store s && slots.contains(s.address())) written.add(s.address());
            }
            uses.put(block, read);
            kills.put(block, written);
        }
        List<BasicBlock> reverse = new ArrayList<>(function.blocks());
        Collections.reverse(reverse);
        ArrayDeque<BasicBlock> pending = new ArrayDeque<>(reverse);
        Set<BasicBlock> queued = new HashSet<>(reverse);
        while (!pending.isEmpty()) {
            BasicBlock block = pending.remove();
            queued.remove(block);
            Set<Value> live = liveOut(block, cfg, liveIn);
            live.removeAll(kills.get(block));
            live.addAll(uses.get(block));
            if (!live.equals(liveIn.put(block, live))) {
                for (BasicBlock pred : cfg.predecessors(block)) {
                    if (uses.containsKey(pred) && queued.add(pred)) pending.add(pred);
                }
            }
        }
        boolean changed = false;
        for (BasicBlock block : function.blocks()) {
            Set<Value> live = liveOut(block, cfg, liveIn);
            List<Instruction> kept = new ArrayList<>(block.instructions().size());
            for (int i = block.instructions().size() - 1; i >= 0; i--) {
                Instruction instruction = block.instructions().get(i);
                if (instruction instanceof Load l && slots.contains(l.address())) live.add(l.address());
                if (instruction instanceof Store s && slots.contains(s.address()) && !live.remove(s.address())) {
                    changed = true;
                } else kept.add(instruction);
            }
            Collections.reverse(kept);
            block.instructions().clear();
            block.instructions().addAll(kept);
        }
        return changed;
    }

    private static Set<Value> liveOut(BasicBlock block, ControlFlow cfg, Map<BasicBlock, Set<Value>> liveIn) {
        Set<Value> live = new HashSet<>();
        for (BasicBlock succ : cfg.successors(block)) live.addAll(liveIn.getOrDefault(succ, Set.of()));
        return live;
    }
}
