package org.buaa.ir;

import java.util.ArrayList;
import java.util.List;

/** Target-independent, typed LLVM subset. Backends and passes consume this model, never the AST. */
public final class Ir {
    private Ir() { }

    public enum Kind { VOID, I1, I8, I32, POINTER, ARRAY }

    public record Type(Kind kind, Type element, int length) {
        public static final Type VOID = new Type(Kind.VOID, null, 0);
        public static final Type I1 = new Type(Kind.I1, null, 0);
        public static final Type I8 = new Type(Kind.I8, null, 0);
        public static final Type I32 = new Type(Kind.I32, null, 0);

        public Type pointer() { return new Type(Kind.POINTER, this, 0); }
        public Type array(int count) {
            if (count < 0) throw new IllegalArgumentException("Negative array length");
            return new Type(Kind.ARRAY, this, count);
        }

        @Override public String toString() {
            return switch (kind) {
                case VOID -> "void";
                case I1 -> "i1";
                case I8 -> "i8";
                case I32 -> "i32";
                case POINTER -> element + "*";
                case ARRAY -> "[" + length + " x " + element + "]";
            };
        }
    }

    public record Value(Type type, String name) {
        public static Value constant(Type type, int value) {
            if (type.equals(Type.I8)) value &= 255;
            if (type.equals(Type.I1)) value &= 1;
            return new Value(type, Integer.toString(value));
        }
        public boolean isConstant() { return !name.startsWith("%") && !name.startsWith("@"); }
        public String typed() { return type + " " + name; }
    }

    public record Signature(String name, Type returnType, List<Type> parameterTypes) {
        public Signature { parameterTypes = List.copyOf(parameterTypes); }
    }

    /** Missing trailing initializers are zero; this also represents large zero-filled objects compactly. */
    public record Global(Value address, Type objectType, boolean constant, List<Integer> initializers) {
        public Global { initializers = List.copyOf(initializers); }
    }

    public static final class Module {
        private final List<Global> globals = new ArrayList<>();
        private final List<Signature> declarations = new ArrayList<>();
        private final List<Function> functions = new ArrayList<>();
        public List<Global> globals() { return globals; }
        public List<Signature> declarations() { return declarations; }
        public List<Function> functions() { return functions; }
        public String llvm() { return new IrPrinter().print(this); }
    }

    public static final class Function {
        private final Signature signature;
        private final List<Value> parameters;
        private final List<BasicBlock> blocks = new ArrayList<>();
        private int nextValue;
        private int nextBlock;

        public Function(Signature signature) {
            this.signature = signature;
            List<Value> parameters = new ArrayList<>();
            for (Type type : signature.parameterTypes()) parameters.add(temporary(type));
            this.parameters = List.copyOf(parameters);
        }
        public Signature signature() { return signature; }
        public List<Value> parameters() { return parameters; }
        public List<BasicBlock> blocks() { return blocks; }
        public Value temporary(Type type) { return new Value(type, "%v" + nextValue++); }
        public BasicBlock block() {
            BasicBlock block = new BasicBlock("b" + nextBlock++);
            blocks.add(block);
            return block;
        }
        // Hoist all object allocations to entry so declarations inside loops do not grow the stack.
        public Value allocate(Type type) {
            Value address = temporary(type.pointer());
            blocks.get(0).instructions().add(0, new Alloca(address, type));
            return address;
        }
    }

    public static final class BasicBlock {
        private final String name;
        private final List<Instruction> instructions = new ArrayList<>();
        public BasicBlock(String name) { this.name = name; }
        public String name() { return name; }
        public List<Instruction> instructions() { return instructions; }
        public boolean terminated() {
            return !instructions.isEmpty() && instructions.get(instructions.size() - 1).terminator();
        }
        public void add(Instruction instruction) {
            if (terminated()) throw new IllegalStateException("Instruction after terminator in " + name);
            instructions.add(instruction);
        }
    }

    public interface Instruction {
        default Value result() { return null; }
        default boolean terminator() { return false; }
    }
    public record Alloca(Value result, Type allocatedType) implements Instruction { }
    public record Load(Value result, Value address) implements Instruction { }
    public record Store(Value value, Value address) implements Instruction { }
    public enum BinaryOp { ADD, SUB, MUL, SDIV, SREM, SHL, ASHR, LSHR, AND }
    public record Binary(Value result, BinaryOp operation, Value left, Value right) implements Instruction { }
    public enum Predicate { EQ, NE, SLT, SLE, SGT, SGE }
    public record Compare(Value result, Predicate predicate, Value left, Value right) implements Instruction { }
    public enum CastOp { ZEXT, TRUNC }
    public record Cast(Value result, CastOp operation, Value operand) implements Instruction { }
    /** Indexes an array object (0,index) or an array parameter (index). */
    public record Gep(Value result, Value base, Value index) implements Instruction { }
    public record Call(Value result, Signature callee, List<Value> arguments) implements Instruction {
        public Call { arguments = List.copyOf(arguments); }
    }
    public record Jump(BasicBlock target) implements Instruction {
        @Override public boolean terminator() { return true; }
    }
    public record Branch(Value condition, BasicBlock whenTrue, BasicBlock whenFalse) implements Instruction {
        @Override public boolean terminator() { return true; }
    }
    public record Return(Value value) implements Instruction {
        @Override public boolean terminator() { return true; }
    }
}
