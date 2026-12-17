package org.buaa.ir;

import static org.buaa.ir.Ir.*;

public final class InductionOptimizerTest {
    public static void main(String[] args) {
        fastForward();
        Function scaled = compile("int i=1; while(i<100){put_int(i*7); i=i+3;} return 0;");
        Value original = updateAddress(scaled);
        require(InductionOptimizer.run(scaled), "strength-reduce a scaled induction variable");
        require(all(scaled).noneMatch(i -> i instanceof Binary b && b.operation() == BinaryOp.MUL),
                "multiplications are replaced by one recurrence");
        require(compareWith(scaled, Predicate.NE, 700), "scaled equality bound at the first failing iteration");
        ScalarOptimizer.run(scaled);
        require(stores(scaled, original) == 0, "dead-code elimination removes the original induction cycle");

        Function descending = compile("int i=30; while(2<=i){i=i-4;put_int(i*5);} return i;");
        original = updateAddress(descending);
        require(InductionOptimizer.run(descending), "descending nonunit stride");
        require(compareWith(descending, Predicate.NE, -10), "overshoot in a reversed inclusive condition");
        require(stores(descending, original) == 2, "retain the induction variable live at exit");
        require(all(descending).anyMatch(i -> i instanceof Binary b
                        && b.operation() == BinaryOp.ADD && b.right().equals(number(-20))),
                "post-increment uses get the next derived value");

        Function secondary = compile("""
                int i=0; int j=5;
                while(i<50){put_int(j);i=i+1;j=j+2;}
                return 0;
                """);
        require(InductionOptimizer.run(secondary) && compareWith(secondary, Predicate.NE, 105),
                "replace a loop guard with an existing live recurrence");

        Function aliasedValues = compile("""
                int i=0; while(i<9){put_int(i*1073741824); i=i+1;}
                return 0;
                """);
        require(InductionOptimizer.run(aliasedValues), "reduce products even when they wrap");
        require(compareWith(aliasedValues, Predicate.NE, 9), "use an injective counter for exit tests");

        Function wrap = compile("int i=2147483646; while(i<=2147483647){i=i+3;} return i;");
        require(!InductionOptimizer.run(wrap), "reject signed wraparound when proving a trip count");
        Function reset = compile("int i=0; while(i<50){if(get_int())i=0;put_int(i*3);i=i+1;} return i;");
        require(!InductionOptimizer.run(reset), "a second assignment invalidates the recurrence");

        Function dynamic = compile("int n=get_int(); int i=0; while(i<n){put_int(i*3);i=i+1;} return i;");
        require(InductionOptimizer.run(dynamic), "reduce products with an unknown trip count");
        require(all(dynamic).anyMatch(i -> i instanceof Compare c && c.predicate() == Predicate.SLT),
                "retain the signed guard when the bound is unknown");

        Function shift = compile("int i=0; while(i<80){put_int(i*8);i=i+1;} return i;");
        ScalarOptimizer.run(shift);
        InductionOptimizer.run(shift);
        require(all(shift).anyMatch(i -> i instanceof Binary b && b.operation() == BinaryOp.SHL)
                && all(shift).filter(i -> i instanceof Alloca).count() == 1,
                "a live base counter and a single shift need no second recurrence");

        Function phases = compile("""
                int i=0; int j=3;
                while(i<50){put_int(i*3);put_int(j*5);i=i+1;put_int(i*3);j=j+4;put_int(j*5);}
                return i+j;
                """);
        ScalarOptimizer.run(phases);
        require(InductionOptimizer.run(phases) &&
                all(phases).noneMatch(i -> i instanceof Binary b && b.operation() == BinaryOp.MUL),
                "reduce pre- and post-increment scaled uses of two simultaneous counters");
        System.out.println("Passed induction checks (scaled recurrences, live exits, condition replacement, overflow).");
    }

    private static void fastForward() {
        checkLoops("int n=get_int();int i=2;int j=7;while(i<n){i=i+1;j=j-3;}return i+j;", 0);
        checkLoops("int n=get_int();int i=17;while(i>n){i=i-1;}return i;", 0);
        checkLoops("int i=3;int j=2;while(i<99999){i=i+5;j=j+3;}return i+j;", 0);
        checkLoops("int n=get_int();int i=0;while(i<=n){i=i+1;}return i;", 1);
        checkLoops("int n=get_int();int i=0;while(i<n){i=i+2;}return i;", 1);
        checkLoops("int n=get_int();int i=0;int s=0;while(i<n){s=s+i;i=i+1;}return s;", 0);
        checkLoops("int n=get_int();int x=get_int();int i=0;int s=7;while(i<n){s=s+x;i=i+1;}return s;", 0);
        checkLoops("int n=get_int();int i=7;int s=3;while(i>n){i=i-1;s=s-i*5;}return s+i;", 0);
        checkLoops("int n=get_int();int i=2;int s=3;while(n>i){s=s+i+2;i=i+1;}return s+i;", 0);
        checkLoops("int n=get_int();int i=0;int s=0;while(i<n){s=s+i*i;i=i+1;}return s;", 2);
        checkLoops("int n=get_int();int i=0;int s=0;int t=0;while(i<n){s=s+i;t=t+s;i=i+1;}return t;", 2);
        checkLoops("int n=get_int();int i=0;while(i<n){put_int(i);i=i+1;}return i;", 1);
        checkLoops("int n=get_int();int i=0;while(i<n){n=n-1;i=i+1;}return i;", 1);
        Function inclusive = checkLoops("int n=get_int();int x=get_int();int i=1;int s=0;"
                + "while(i<=n){s=s+x;i=i+1;}return s;", 1);
        require(all(inclusive).anyMatch(i -> i instanceof Binary b && b.operation() == BinaryOp.MUL),
                "batch an inclusive loop using the total increment");
        Function dynamic = checkLoops("int a=get_int();int d=get_int();int q=0;"
                + "while(a>=d){q=q+1;a=a-d;}return q+a;", 1);
        require(compareWith(dynamic, Predicate.SGT, 0)
                        && all(dynamic).anyMatch(i -> i instanceof Binary b && b.operation() == BinaryOp.SDIV),
                "guard the batch length calculation when the stride is unknown");
    }

    private static Function checkLoops(String body, int expected) {
        Ir.Module module = IrPipeline.optimized().run(IrGeneratorTest.compile("int main(){" + body + "}"));
        IrGeneratorTest.verifyOptimized(module);
        Function f = module.functions().get(0);
        require(LoopOptimizer.naturalLoops(new ControlFlow(f), f).size() == expected, "loop count for " + body);
        return f;
    }

    private static Function compile(String body) {
        return IrGeneratorTest.compile("int main() {" + body + "}").functions().get(0);
    }

    private static java.util.stream.Stream<Instruction> all(Function f) {
        return f.blocks().stream().flatMap(block -> block.instructions().stream());
    }

    private static Value updateAddress(Function f) {
        return all(f).filter(i -> i instanceof Alloca).findFirst().orElseThrow().result();
    }

    private static boolean compareWith(Function f, Predicate predicate, int bound) {
        return all(f).anyMatch(i -> i instanceof Compare c && c.predicate() == predicate
                && c.right().equals(number(bound)));
    }

    private static long stores(Function f, Value slot) {
        return all(f).filter(i -> i instanceof Store s && s.address().equals(slot)).count();
    }

    private static Value number(int value) { return Value.constant(Type.I32, value); }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
