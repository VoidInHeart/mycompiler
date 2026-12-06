package org.buaa.ir;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.buaa.ir.Ir.*;

/** The use and definition positions of the typed instruction set. */
public final class IrOps {
    private IrOps() { }

    public static List<Value> operands(Instruction instruction) {
        if (instruction instanceof Binary i) return List.of(i.left(), i.right());
        if (instruction instanceof Compare i) return List.of(i.left(), i.right());
        if (instruction instanceof Cast i) return List.of(i.operand());
        if (instruction instanceof Gep i) return List.of(i.base(), i.index());
        if (instruction instanceof Load i) return List.of(i.address());
        if (instruction instanceof Store i) return List.of(i.value(), i.address());
        if (instruction instanceof Call i) return i.arguments();
        if (instruction instanceof Branch i) return List.of(i.condition());
        if (instruction instanceof Return i) return i.value() == null ? List.of() : List.of(i.value());
        if (instruction instanceof Jump || instruction instanceof Alloca) return List.of();
        throw new IllegalArgumentException("Unknown IR instruction: " + instruction);
    }

    static Instruction rewrite(Instruction instruction, UnaryOperator<Value> replace) {
        return map(instruction, instruction.result(), replace);
    }

    static Instruction withResult(Instruction instruction, Value result) {
        return map(instruction, result, UnaryOperator.identity());
    }

    private static Instruction map(Instruction instruction, Value result, UnaryOperator<Value> use) {
        if (instruction instanceof Binary i) return new Binary(result, i.operation(), use.apply(i.left()), use.apply(i.right()));
        if (instruction instanceof Compare i) return new Compare(result, i.predicate(), use.apply(i.left()), use.apply(i.right()));
        if (instruction instanceof Cast i) return new Cast(result, i.operation(), use.apply(i.operand()));
        if (instruction instanceof Gep i) return new Gep(result, use.apply(i.base()), use.apply(i.index()));
        if (instruction instanceof Load i) return new Load(result, use.apply(i.address()));
        if (instruction instanceof Store i) return new Store(use.apply(i.value()), use.apply(i.address()));
        if (instruction instanceof Call i) return new Call(result, i.callee(), i.arguments().stream().map(use).toList());
        if (instruction instanceof Branch i) return new Branch(use.apply(i.condition()), i.whenTrue(), i.whenFalse());
        if (instruction instanceof Return i) return new Return(i.value() == null ? null : use.apply(i.value()));
        if (instruction instanceof Alloca i) return new Alloca(result, i.allocatedType());
        if (instruction instanceof Jump) return instruction;
        throw new IllegalArgumentException("Unknown IR instruction: " + instruction);
    }

    /** Such stack slots can only be read or written by a direct load or store in this function. */
    public static Set<Value> privateScalars(Function function) {
        Set<Value> slots = new HashSet<>();
        Set<Value> escaped = new HashSet<>();
        for (BasicBlock block : function.blocks()) {
            for (Instruction instruction : block.instructions()) {
                if (instruction instanceof Alloca i) {
                    Kind kind = i.allocatedType().kind();
                    if (kind == Kind.I1 || kind == Kind.I8 || kind == Kind.I32) slots.add(i.result());
                } else if (instruction instanceof Store i) {
                    if (i.value().type().kind() == Kind.POINTER) escaped.add(i.value());
                } else if (!(instruction instanceof Load)) {
                    for (Value operand : operands(instruction)) {
                        if (operand.type().kind() == Kind.POINTER) escaped.add(operand);
                    }
                }
            }
        }
        slots.removeAll(escaped);
        return slots;
    }
}
