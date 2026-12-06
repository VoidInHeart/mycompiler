package org.buaa.backend.mips;

import org.buaa.ir.Ir;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.buaa.ir.Ir.*;

/** MARS backend with function-wide register allocation, word-sized spills and packed byte objects. */
public final class MipsGenerator {
    private final boolean allocateRegisters;
    private final StringBuilder out = new StringBuilder();
    private final Map<String, String> globals = new HashMap<>();
    private final Map<String, Signature> definitions = new HashMap<>();
    private Function function;
    private Frame frame;

    public MipsGenerator() { this(true); }

    public MipsGenerator(boolean allocateRegisters) { this.allocateRegisters = allocateRegisters; }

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
        frame = new Frame(function, allocateRegisters ? GlobalRegisterAllocator.allocate(function) : Map.of());
        line("");
        line("# @" + function.signature().name() + ", frame=" + frame.size + " bytes");
        label(functionLabel(function.signature().name()));
        addOffset("$sp", "$sp", -frame.size);
        memory("sw", "$ra", "$sp", frame.size - 4);
        memory("sw", "$fp", "$sp", frame.size - 8);
        line("  move $fp, $sp");
        frame.savedRegisters.forEach((register, offset) -> memory("sw", register, "$fp", offset));
        for (int i = 0; i < function.parameters().size(); i++) {
            Value parameter = function.parameters().get(i);
            String target = destination(parameter, "$t0");
            memory("lw", target, "$fp", Math.addExact(frame.size, Math.multiplyExact(i, 4)));
            normalize(parameter.type(), target);
            save(parameter, target);
        }
        for (BasicBlock block : function.blocks()) {
            label(blockLabel(block));
            for (Instruction instruction : block.instructions()) instruction(instruction);
        }
        label(returnLabel());
        frame.savedRegisters.forEach((register, offset) -> memory("lw", register, "$fp", offset));
        line("  move $sp, $fp");
        memory("lw", "$ra", "$sp", frame.size - 4);
        memory("lw", "$fp", "$sp", frame.size - 8);
        addOffset("$sp", "$sp", frame.size);
        transfer("jr $ra");
    }

    private void instruction(Instruction instruction) {
        if (instruction instanceof Alloca) return; // Object space is reserved once in the frame.
        if (instruction instanceof Load i) {
            String target = destination(i.result(), "$t1");
            String slot = frame.scalarRegisters.get(i.address());
            if (slot != null) move(target, slot);
            else {
                String address = source(i.address(), "$t0");
                memory(bytes(i.result().type()) == 1 ? "lbu" : "lw", target, address, 0);
            }
            save(i.result(), target);
        } else if (instruction instanceof Store i) {
            String slot = frame.scalarRegisters.get(i.address());
            if (slot != null) readInto(i.value(), slot);
            else {
                String address = source(i.address(), "$t0");
                String value = source(i.value(), "$t1");
                memory(bytes(i.value().type()) == 1 ? "sb" : "sw", value, address, 0);
            }
        } else if (instruction instanceof Binary i) {
            String target = destination(i.result(), "$t2");
            binary(i, target);
            normalize(i.result().type(), target);
            save(i.result(), target);
        } else if (instruction instanceof Compare i) {
            String left = source(i.left(), "$t0");
            String right = source(i.right(), "$t1");
            String target = destination(i.result(), "$t2");
            switch (i.predicate()) {
                case EQ -> { op("xor", target, left, right); op("sltiu", target, target, "1"); }
                case NE -> { op("xor", target, left, right); op("sltu", target, "$zero", target); }
                case SLT -> op("slt", target, left, right);
                case SGT -> op("slt", target, right, left);
                case SLE -> { op("slt", target, right, left); op("xori", target, target, "1"); }
                case SGE -> { op("slt", target, left, right); op("xori", target, target, "1"); }
            }
            save(i.result(), target);
        } else if (instruction instanceof Cast i) {
            String target = destination(i.result(), "$t0");
            readInto(i.operand(), target);
            normalize(i.operation() == CastOp.TRUNC ? i.result().type() : i.operand().type(), target);
            save(i.result(), target);
        } else if (instruction instanceof Gep i) {
            String base = source(i.base(), "$t0");
            String index = source(i.index(), "$t1");
            Type element = i.result().type().element();
            if (bytes(element) == 4) {
                op("sll", "$t1", index, "2");
                index = "$t1";
            } else if (bytes(element) != 1) throw new IllegalArgumentException("Unsupported GEP element: " + element);
            String target = destination(i.result(), "$t2");
            op("addu", target, base, index);
            save(i.result(), target);
        } else if (instruction instanceof Call i) {
            call(i);
        } else if (instruction instanceof Jump i) {
            transfer("j " + blockLabel(i.target()));
        } else if (instruction instanceof Branch i) {
            String condition = source(i.condition(), "$t0");
            // Use a nearby conditional target and absolute jumps, avoiding the 16-bit branch range limit.
            String nearby = blockLabel(i.whenTrue()) + "_edge_" + frame.nextEdge++;
            transfer("beq " + condition + ", $zero, " + nearby);
            transfer("j " + blockLabel(i.whenTrue()));
            label(nearby);
            transfer("j " + blockLabel(i.whenFalse()));
        } else if (instruction instanceof Return i) {
            if (i.value() != null) readInto(i.value(), "$v0");
            transfer("j " + returnLabel());
        } else throw new IllegalArgumentException("Unsupported IR instruction: " + instruction.getClass());
    }

    private void binary(Binary i, String target) {
        String left = source(i.left(), "$t0");
        String shift = switch (i.operation()) {
            case SHL -> "sll";
            case LSHR -> "srl";
            case ASHR -> "sra";
            default -> null;
        };
        if (shift != null) {
            if (i.operation() == BinaryOp.ASHR && !i.left().type().equals(Type.I32)) {
                int padding = i.left().type().equals(Type.I8) ? 24 : 31;
                op("sll", "$t0", left, Integer.toString(padding));
                line("  sra $t0, $t0, " + padding);
                left = "$t0";
            }
            if (i.right().isConstant()) op(shift, target, left, i.right().name());
            else op(shift + "v", target, left, source(i.right(), "$t1"));
            return;
        }
        if (i.operation() == BinaryOp.AND && i.right().isConstant()) {
            int mask = Integer.parseInt(i.right().name());
            if ((mask & 0xffff) == mask) {
                op("andi", target, left, Integer.toString(mask));
                return;
            }
        }
        String right = source(i.right(), "$t1");
        switch (i.operation()) {
            case ADD -> op("addu", target, left, right);
            case SUB -> op("subu", target, left, right);
            case MUL -> { line("  mult " + left + ", " + right); line("  mflo " + target); }
            case SDIV, SREM -> {
                line("  div " + left + ", " + right);
                line((i.operation() == BinaryOp.SDIV ? "  mflo " : "  mfhi ") + target);
            }
            case AND -> op("and", target, left, right);
            default -> throw new IllegalArgumentException("Unsupported binary operation: " + i.operation());
        }
    }

    private void call(Call call) {
        if (definitions.containsKey(call.callee().name())) {
            for (int i = 0; i < call.arguments().size(); i++) {
                String value = source(call.arguments().get(i), "$t0");
                memory("sw", value, "$sp", Math.multiplyExact(i, 4));
            }
            transfer("jal " + functionLabel(call.callee().name()));
        } else {
            for (int i = 0; i < call.arguments().size(); i++) readInto(call.arguments().get(i), "$a" + i);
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

    private String destination(Value value, String scratch) { return frame.registers.getOrDefault(value, scratch); }

    /** Allocated operands can be read in place. All other values are materialized in scratch. */
    private String source(Value value, String scratch) {
        String allocated = frame.registers.get(value);
        if (allocated != null) return allocated;
        if (value.isConstant()) line("  li " + scratch + ", " + value.name());
        else if (globals.containsKey(value.name())) line("  la " + scratch + ", " + globals.get(value.name()));
        else if (frame.objects.containsKey(value)) addOffset(scratch, "$fp", frame.objects.get(value));
        else {
            Integer offset = frame.values.get(value);
            if (offset == null) throw new IllegalStateException("IR value has no storage: " + value);
            memory("lw", scratch, "$fp", offset);
        }
        return scratch;
    }

    private void readInto(Value value, String target) { move(target, source(value, target)); }

    private void save(Value value, String register) {
        String target = frame.registers.get(value);
        if (target == null) memory("sw", register, "$fp", frame.values.get(value));
        else move(target, register);
    }

    private void move(String target, String from) {
        if (!target.equals(from)) line("  move " + target + ", " + from);
    }

    private void op(String mnemonic, String target, String left, String right) {
        line("  " + mnemonic + " " + target + ", " + left + ", " + right);
    }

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
        private final Map<Value, String> registers;
        private final Map<Value, String> scalarRegisters = new HashMap<>();
        private final Map<String, Integer> savedRegisters = new LinkedHashMap<>();
        private final Map<Value, Integer> objects = new HashMap<>();
        private final Map<Value, Integer> values = new HashMap<>();
        private int cursor;
        private final int size;
        private int nextEdge;

        Frame(Function function, Map<Value, String> registers) {
            this.registers = registers;
            int maximumArguments = 0;
            for (BasicBlock block : function.blocks()) {
                for (Instruction instruction : block.instructions()) {
                    if (instruction instanceof Call call) maximumArguments = Math.max(maximumArguments, call.arguments().size());
                }
            }
            cursor = Math.multiplyExact(maximumArguments, 4);
            for (Value parameter : function.parameters()) {
                if (!registers.containsKey(parameter)) values.put(parameter, reserve(4));
            }
            for (BasicBlock block : function.blocks()) {
                for (Instruction instruction : block.instructions()) {
                    if (instruction instanceof Alloca allocation) {
                        String register = registers.get(allocation.result());
                        if (register != null) scalarRegisters.put(allocation.result(), register);
                        else objects.put(allocation.result(), reserve(Math.max(1, bytes(allocation.allocatedType()))));
                    } else if (instruction.result() != null && !registers.containsKey(instruction.result())) {
                        values.put(instruction.result(), reserve(4));
                    }
                }
            }
            registers.values().stream().filter(r -> r.startsWith("$s")).distinct().sorted()
                    .forEach(r -> savedRegisters.put(r, reserve(4)));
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
