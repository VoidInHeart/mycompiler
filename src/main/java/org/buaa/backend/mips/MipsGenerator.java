package org.buaa.backend.mips;

import org.buaa.ir.Ir;

import java.util.HashMap;
import java.util.Map;

import static org.buaa.ir.Ir.*;

/** Baseline MARS backend: fixed frames, word-sized SSA spills, packed byte char objects. */
public final class MipsGenerator {
    private final StringBuilder out = new StringBuilder();
    private final Map<String, String> globals = new HashMap<>();
    private final Map<String, Signature> definitions = new HashMap<>();
    private Function function;
    private Frame frame;

    public String generate(Ir.Module module) {
        out.setLength(0);
        globals.clear();
        definitions.clear();
        for (Function function : module.functions()) definitions.put(function.signature().name(), function.signature());
        line("# Generated from typed LLVM IR; MARS MIPS32");
        line(".data");
        for (Global global : module.globals()) global(global);
        line(".text");
        line(".globl main");
        label("main");
        transfer("jal " + functionLabel("main"));
        line("  li $v0, 10");
        line("  syscall");
        for (Function function : module.functions()) function(function);
        return out.toString();
    }

    private void global(Global global) {
        String name = "__global_" + globals.size();
        globals.put(global.address().name(), name);
        Type element = global.objectType().kind() == Kind.ARRAY ? global.objectType().element() : global.objectType();
        int length = global.objectType().kind() == Kind.ARRAY ? global.objectType().length() : 1;
        line(".align 2");
        label(name);
        int explicit = Math.min(length, global.initializers().size());
        while (explicit > 0 && global.initializers().get(explicit - 1) == 0) explicit--;
        for (int i = 0; i < explicit; i += 16) {
            StringBuilder values = new StringBuilder(element.equals(Type.I8) ? "  .byte " : "  .word ");
            for (int j = i; j < Math.min(i + 16, explicit); j++) {
                if (j != i) values.append(", ");
                int value = global.initializers().get(j);
                values.append(element.equals(Type.I8) ? value & 255 : value);
            }
            line(values.toString());
        }
        int remaining = Math.multiplyExact(length - explicit, bytes(element));
        if (remaining > 0 || length == 0) line("  .space " + Math.max(1, remaining));
    }

    private void function(Function function) {
        this.function = function;
        frame = new Frame(function);
        line("");
        line("# @" + function.signature().name() + ", frame=" + frame.size + " bytes");
        label(functionLabel(function.signature().name()));
        addOffset("$sp", "$sp", -frame.size);
        memory("sw", "$ra", "$sp", frame.size - 4);
        memory("sw", "$fp", "$sp", frame.size - 8);
        line("  move $fp, $sp");
        for (int i = 0; i < function.parameters().size(); i++) {
            Value parameter = function.parameters().get(i);
            memory("lw", "$t0", "$fp", Math.addExact(frame.size, Math.multiplyExact(i, 4)));
            if (parameter.type().equals(Type.I8)) line("  andi $t0, $t0, 255");
            save(parameter, "$t0");
        }
        for (BasicBlock block : function.blocks()) {
            label(blockLabel(block));
            for (Instruction instruction : block.instructions()) instruction(instruction);
        }
        label(returnLabel());
        line("  move $sp, $fp");
        memory("lw", "$ra", "$sp", frame.size - 4);
        memory("lw", "$fp", "$sp", frame.size - 8);
        addOffset("$sp", "$sp", frame.size);
        transfer("jr $ra");
    }

    private void instruction(Instruction instruction) {
        if (instruction instanceof Alloca) return; // Object space is reserved once in the frame.
        if (instruction instanceof Load i) {
            read(i.address(), "$t0");
            line("  " + (i.result().type().equals(Type.I8) || i.result().type().equals(Type.I1) ? "lbu" : "lw") + " $t1, 0($t0)");
            save(i.result(), "$t1");
        } else if (instruction instanceof Store i) {
            read(i.address(), "$t0");
            read(i.value(), "$t1");
            line("  " + (i.value().type().equals(Type.I8) || i.value().type().equals(Type.I1) ? "sb" : "sw") + " $t1, 0($t0)");
        } else if (instruction instanceof Binary i) {
            binary(i);
            normalize(i.result().type(), "$t2");
            save(i.result(), "$t2");
        } else if (instruction instanceof Compare i) {
            read(i.left(), "$t0");
            read(i.right(), "$t1");
            switch (i.predicate()) {
                case EQ -> { line("  xor $t2, $t0, $t1"); line("  sltiu $t2, $t2, 1"); }
                case NE -> { line("  xor $t2, $t0, $t1"); line("  sltu $t2, $zero, $t2"); }
                case SLT -> line("  slt $t2, $t0, $t1");
                case SGT -> line("  slt $t2, $t1, $t0");
                case SLE -> { line("  slt $t2, $t1, $t0"); line("  xori $t2, $t2, 1"); }
                case SGE -> { line("  slt $t2, $t0, $t1"); line("  xori $t2, $t2, 1"); }
            }
            save(i.result(), "$t2");
        } else if (instruction instanceof Cast i) {
            read(i.operand(), "$t0");
            normalize(i.operation() == CastOp.TRUNC ? i.result().type() : i.operand().type(), "$t0");
            save(i.result(), "$t0");
        } else if (instruction instanceof Gep i) {
            read(i.base(), "$t0");
            read(i.index(), "$t1");
            Type element = i.result().type().element();
            if (bytes(element) == 4) line("  sll $t1, $t1, 2");
            else if (bytes(element) != 1) throw new IllegalArgumentException("Unsupported GEP element: " + element);
            line("  addu $t2, $t0, $t1");
            save(i.result(), "$t2");
        } else if (instruction instanceof Call i) {
            call(i);
        } else if (instruction instanceof Jump i) {
            transfer("j " + blockLabel(i.target()));
        } else if (instruction instanceof Branch i) {
            read(i.condition(), "$t0");
            // Use a nearby conditional target and absolute jumps, avoiding the 16-bit branch range limit.
            String nearby = blockLabel(i.whenTrue()) + "_edge_" + frame.nextEdge++;
            transfer("beq $t0, $zero, " + nearby);
            transfer("j " + blockLabel(i.whenTrue()));
            label(nearby);
            transfer("j " + blockLabel(i.whenFalse()));
        } else if (instruction instanceof Return i) {
            if (i.value() != null) read(i.value(), "$v0");
            transfer("j " + returnLabel());
        } else throw new IllegalArgumentException("Unsupported IR instruction: " + instruction.getClass());
    }

    private void binary(Binary i) {
        read(i.left(), "$t0");
        String shift = switch (i.operation()) {
            case SHL -> "sll";
            case LSHR -> "srl";
            case ASHR -> "sra";
            default -> null;
        };
        if (shift != null) {
            if (i.operation() == BinaryOp.ASHR && !i.left().type().equals(Type.I32)) {
                int padding = i.left().type().equals(Type.I8) ? 24 : 31;
                line("  sll $t0, $t0, " + padding);
                line("  sra $t0, $t0, " + padding);
            }
            if (i.right().isConstant()) line("  " + shift + " $t2, $t0, " + i.right().name());
            else {
                read(i.right(), "$t1");
                line("  " + shift + "v $t2, $t0, $t1");
            }
            return;
        }
        if (i.operation() == BinaryOp.AND && i.right().isConstant()) {
            int mask = Integer.parseInt(i.right().name());
            if ((mask & 0xffff) == mask) {
                line("  andi $t2, $t0, " + mask);
                return;
            }
        }
        read(i.right(), "$t1");
        switch (i.operation()) {
            case ADD -> line("  addu $t2, $t0, $t1");
            case SUB -> line("  subu $t2, $t0, $t1");
            case MUL -> { line("  mult $t0, $t1"); line("  mflo $t2"); }
            case SDIV -> { line("  div $t0, $t1"); line("  mflo $t2"); }
            case SREM -> { line("  div $t0, $t1"); line("  mfhi $t2"); }
            case AND -> line("  and $t2, $t0, $t1");
            default -> throw new IllegalArgumentException("Unsupported binary operation: " + i.operation());
        }
    }

    private void call(Call call) {
        if (definitions.containsKey(call.callee().name())) {
            for (int i = 0; i < call.arguments().size(); i++) {
                read(call.arguments().get(i), "$t0");
                memory("sw", "$t0", "$sp", Math.multiplyExact(i, 4));
            }
            transfer("jal " + functionLabel(call.callee().name()));
        } else {
            for (int i = 0; i < call.arguments().size(); i++) read(call.arguments().get(i), "$a" + i);
            int service = switch (call.callee().name()) {
                case "get_int" -> 5;
                case "get_char" -> 12;
                case "get_string" -> 8;
                case "put_int" -> 1;
                case "put_char" -> 11;
                case "put_string", "put_str" -> 4;
                default -> throw new IllegalArgumentException("Unknown runtime function: " + call.callee().name());
            };
            line("  li $v0, " + service);
            line("  syscall");
        }
        if (call.result() != null) {
            normalize(call.result().type(), "$v0");
            save(call.result(), "$v0");
        }
    }

    private void read(Value value, String register) {
        if (value.isConstant()) line("  li " + register + ", " + value.name());
        else if (globals.containsKey(value.name())) line("  la " + register + ", " + globals.get(value.name()));
        else if (frame.objects.containsKey(value)) addOffset(register, "$fp", frame.objects.get(value));
        else {
            Integer offset = frame.values.get(value);
            if (offset == null) throw new IllegalStateException("IR value has no storage: " + value);
            memory("lw", register, "$fp", offset);
        }
    }

    private void save(Value value, String register) { memory("sw", register, "$fp", frame.values.get(value)); }

    private void normalize(Type type, String register) {
        if (type.equals(Type.I8) || type.equals(Type.I1)) {
            line("  andi " + register + ", " + register + ", " + (type.equals(Type.I8) ? 255 : 1));
        }
    }

    /** $t8 is reserved for expanded stack offsets; it never holds an IR value. */
    private void memory(String operation, String register, String base, int offset) {
        if (shortImmediate(offset)) line("  " + operation + " " + register + ", " + offset + "(" + base + ")");
        else {
            addOffset("$t8", base, offset);
            line("  " + operation + " " + register + ", 0($t8)");
        }
    }

    private void addOffset(String target, String base, int offset) {
        if (shortImmediate(offset)) line("  addiu " + target + ", " + base + ", " + offset);
        else {
            line("  li $t8, " + offset);
            line("  addu " + target + ", " + base + ", $t8");
        }
    }

    private static boolean shortImmediate(int value) { return value >= Short.MIN_VALUE && value <= Short.MAX_VALUE; }
    private static int bytes(Type type) {
        return switch (type.kind()) {
            case I1, I8 -> 1;
            case I32, POINTER -> 4;
            case ARRAY -> Math.multiplyExact(type.length(), bytes(type.element()));
            default -> throw new IllegalArgumentException("Unsized type: " + type);
        };
    }

    private static int align(int value, int alignment) { return Math.addExact(value, alignment - 1) / alignment * alignment; }
    private static String functionLabel(String name) { return "__fn_" + name; }
    private String blockLabel(BasicBlock block) { return "__bb_" + function.signature().name() + "_" + block.name(); }
    private String returnLabel() { return "__return_" + function.signature().name(); }
    private void label(String value) { line(value + ":"); }
    private void line(String value) { out.append(value).append('\n'); }
    // Explicit nops make output work both with and without delayed branching in MARS.
    private void transfer(String instruction) { line("  " + instruction); line("  nop"); }

    private static final class Frame {
        private final Map<Value, Integer> objects = new HashMap<>();
        private final Map<Value, Integer> values = new HashMap<>();
        private int cursor;
        private final int size;
        private int nextEdge;

        Frame(Function function) {
            int maximumArguments = 0;
            for (BasicBlock block : function.blocks()) {
                for (Instruction instruction : block.instructions()) {
                    if (instruction instanceof Call call) maximumArguments = Math.max(maximumArguments, call.arguments().size());
                }
            }
            cursor = Math.multiplyExact(maximumArguments, 4);
            for (Value parameter : function.parameters()) values.put(parameter, reserve(4));
            for (BasicBlock block : function.blocks()) {
                for (Instruction instruction : block.instructions()) {
                    if (instruction instanceof Alloca allocation) {
                        objects.put(allocation.result(), reserve(Math.max(1, bytes(allocation.allocatedType()))));
                    } else if (instruction.result() != null) values.put(instruction.result(), reserve(4));
                }
            }
            size = align(Math.addExact(cursor, 8), 8);
        }

        private int reserve(int bytes) {
            cursor = align(cursor, 4);
            int offset = cursor;
            cursor = Math.addExact(cursor, bytes);
            return offset;
        }
    }
}
