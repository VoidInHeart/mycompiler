package org.buaa.ir;

import java.util.Locale;
import java.util.stream.Collectors;

import static org.buaa.ir.Ir.*;

/** LLVM textual output is a view of the model, not the interface between compiler stages. */
public final class IrPrinter {
    public String print(Ir.Module module) {
        StringBuilder out = new StringBuilder("; SysY LLVM IR (unsigned i8 char, signed i32 int)\n");
        for (Signature declaration : module.declarations()) {
            out.append("declare ").append(declaration.returnType()).append(" @")
                    .append(declaration.name()).append('(')
                    .append(declaration.parameterTypes().stream().map(Object::toString)
                            .collect(Collectors.joining(", "))).append(")\n");
        }
        out.append('\n');
        for (Global global : module.globals()) {
            out.append(global.address().name()).append(" = ")
                    .append(global.constant() ? "constant " : "global ")
                    .append(global.objectType()).append(' ').append(initializer(global)).append('\n');
        }
        for (Function function : module.functions()) {
            out.append("\ndefine ").append(function.signature().returnType()).append(" @")
                    .append(function.signature().name()).append('(')
                    .append(function.parameters().stream().map(Value::typed).collect(Collectors.joining(", ")))
                    .append(") {\n");
            for (BasicBlock block : function.blocks()) {
                out.append(block.name()).append(":\n");
                for (Instruction instruction : block.instructions()) {
                    out.append("  ").append(instruction(instruction)).append('\n');
                }
            }
            out.append("}\n");
        }
        return out.toString();
    }

    private String initializer(Global global) {
        if (global.objectType().kind() != Kind.ARRAY) {
            return global.initializers().isEmpty() ? "0" : global.initializers().get(0).toString();
        }
        if (global.initializers().stream().allMatch(value -> value == 0)) return "zeroinitializer";
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < global.objectType().length(); i++) {
            if (i != 0) out.append(", ");
            out.append(global.objectType().element()).append(' ')
                    .append(i < global.initializers().size() ? global.initializers().get(i) : 0);
        }
        return out.append(']').toString();
    }

    private String instruction(Instruction instruction) {
        String prefix = instruction.result() == null ? "" : instruction.result().name() + " = ";
        if (instruction instanceof Alloca i) return prefix + "alloca " + i.allocatedType();
        if (instruction instanceof Load i) return prefix + "load " + i.result().type() + ", " + i.address().typed();
        if (instruction instanceof Store i) return "store " + i.value().typed() + ", " + i.address().typed();
        if (instruction instanceof Binary i) return prefix + lower(i.operation()) + " " + i.left().typed() + ", " + i.right().name();
        if (instruction instanceof Compare i) return prefix + "icmp " + lower(i.predicate()) + " " + i.left().typed() + ", " + i.right().name();
        if (instruction instanceof Cast i) return prefix + lower(i.operation()) + " " + i.operand().typed() + " to " + i.result().type();
        if (instruction instanceof Gep i) {
            Type pointee = i.base().type().element();
            return prefix + "getelementptr " + pointee + ", " + i.base().typed()
                    + (pointee.kind() == Kind.ARRAY ? ", i32 0" : "") + ", " + i.index().typed();
        }
        if (instruction instanceof Call i) return prefix + "call " + i.callee().returnType() + " @" + i.callee().name()
                + "(" + i.arguments().stream().map(Value::typed).collect(Collectors.joining(", ")) + ")";
        if (instruction instanceof Jump i) return "br label %" + i.target().name();
        if (instruction instanceof Branch i) return "br " + i.condition().typed() + ", label %" + i.whenTrue().name() + ", label %" + i.whenFalse().name();
        if (instruction instanceof Return i) return "ret " + (i.value() == null ? "void" : i.value().typed());
        throw new IllegalArgumentException("Unknown IR instruction: " + instruction);
    }

    private static String lower(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
}
