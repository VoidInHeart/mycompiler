package org.buaa.ir;

import java.util.List;

import static org.buaa.ir.Ir.*;

public final class LoopOptimizerTest {
    public static void main(String[] args) {
        invariantChains();
        aliasing();
        countedLoops();
        groupedLoops();
        lastHeaderValue();
        nestedLoops();
        guardedCalls();
        System.out.println("Passed loop unrolling and loop-invariant motion checks.");
    }

    private static void invariantChains() {
        Function f = main("""
                int main(){int n=get_int(); int x=get_int(); int d=get_int(); int i=0;
                  while(i<n){int y=x*3+7; if(i!=0)put_int(y/d); i=i+1;} return 0;}
                """);
        Binary multiply = f.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof Binary b && b.operation() == BinaryOp.MUL)
                .map(i -> (Binary) i).findFirst().orElseThrow();
        Binary add = f.blocks().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof Binary b && b.left().equals(multiply.result()))
                .map(i -> (Binary) i).findFirst().orElseThrow();
        LoopOptimizer.run(f);
        List<Instruction> entry = f.blocks().get(0).instructions();
        require(entry.contains(multiply) && entry.indexOf(multiply) < entry.indexOf(add),
                "dependent invariant arithmetic moves in definition order");
        require(entry.stream().noneMatch(i -> i instanceof Binary b && b.operation() == BinaryOp.SDIV),
                "division by a possibly zero variable stays guarded");
        require(entry.stream().noneMatch(i -> i instanceof Call c && c.callee().name().equals("put_int")),
                "guarded output stays inside the loop");
    }

    private static void aliasing() {
        Function f = IrGeneratorTest.compile("""
                int f(int a[],int b[],int n){int i=0;
                  while(i<n){b[0]=i; put_int(a[0]); i=i+1;} return 0;}
                int main(){int a[2]; return f(a,a,2);}
                """).functions().get(0);
        LoopOptimizer.run(f);
        List<Instruction> entry = f.blocks().get(0).instructions();
        Gep address = entry.stream().filter(i -> i instanceof Gep g && g.base().equals(f.parameters().get(0)))
                .map(i -> (Gep) i).findFirst().orElseThrow();
        require(entry.stream().noneMatch(i -> i instanceof Load load && load.address().equals(address.result())),
                "the array address can move, the potentially aliased element load must execute in the loop");
    }

    private static void countedLoops() {
        checkCount("int i=0; while(i<3){put_int(i);i=i+1;}", 3, 0);
        checkCount("int i=5; while(i>=1){put_int(i);i=i-2;}", 3, 0);
        checkCount("int i=5; while(i<2){put_int(i);i=i+1;}", 0, 0);
        checkCount("int i=0; while(i<99){put_int(i);i=i+1;}", 1, 1);
        checkCount("int i=2147483646; while(i<=2147483647){put_int(i);i=i+1;}", 1, 1);
        checkCount("int i=0; while(i<3){if(get_int())break; put_int(i);i=i+1;}", 1, 1);
    }

    private static void checkCount(String code, int prints, int loops) {
        Function f = main("int main(){" + code + "return 0;}");
        LoopOptimizer.run(f);
        ControlFlow cfg = new ControlFlow(f);
        long count = cfg.reachable().stream().flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof Call c && c.callee().name().equals("put_int")).count();
        require(count == prints, "reachable output calls after unrolling: " + code);
        require(LoopOptimizer.naturalLoops(cfg, f).size() == loops, "remaining loops: " + code);
    }

    private static void groupedLoops() {
        checkGroup("10", 2);
        checkGroup("12", 4);
        checkGroup("15", 3);
        checkGroup("17", 1);
        checkGroup("get_int()", 1);
    }

    private static void checkGroup(String limit, int factor) {
        Function f = main("int main(){int n=" + limit + ";int i=0;"
                + "while(i<n){put_int(i);i=i+1;} return i;}");
        ScalarOptimizer.run(f);
        LoopOptimizer.run(f);
        InductionOptimizer.run(f);
        ScalarOptimizer.run(f);
        var loop = LoopOptimizer.naturalLoops(new ControlFlow(f), f).get(0);
        BasicBlock body = loop.latches().iterator().next();
        Call observe = new Call(null, new Signature("put_int", Type.VOID, List.of(Type.I32)),
                List.of(Value.constant(Type.I32, 71)));
        loop.header().instructions().add(0, observe);
        boolean changed = LoopOptimizer.unrollGroups(f);
        require(changed == (factor > 1), "unroll only proven divisible trip counts " + limit);
        require(loop.header().instructions().stream().filter(observe::equals).count() == 1
                && body.instructions().stream().filter(observe::equals).count() == factor - 1,
                "intermediate header effects are evaluated for each unrolled iteration");
        require(body.instructions().stream().filter(i -> i instanceof Call && !i.equals(observe)).count() == factor,
                "expected grouped body copies for bound " + limit);
        require(!LoopOptimizer.unrollGroups(f), "a grouped body does not expand again");
    }

    private static void lastHeaderValue() {
        Function f = main("int main(){int i=0; while(i<3){put_int(i);i=i+1;} return i;}");
        BasicBlock header = f.blocks().get(1);
        BasicBlock exit = f.blocks().get(3);
        Value lastIndex = ((Load) header.instructions().get(0)).result();
        // A previous global pass may have forwarded the final index directly into the exit block.
        exit.instructions().clear();
        exit.add(new Return(lastIndex));
        LoopOptimizer.run(f);
        ControlFlow cfg = new ControlFlow(f);
        require(LoopOptimizer.naturalLoops(cfg, f).isEmpty(), "small loop with a live-out is unrolled");
        require(cfg.dominates(header, exit) && header.instructions().get(0).result().equals(lastIndex),
                "original final test defines the exit's index after all iterations");
    }

    private static void nestedLoops() {
        Function f = main("""
                int main(){int n=get_int(); int x=get_int(); int i=0;
                  while(i<n){int j=0; while(j<n){put_int(x*7);j=j+1;} i=i+1;} return 0;}
                """);
        ControlFlow cfg = new ControlFlow(f);
        var loops = LoopOptimizer.naturalLoops(cfg, f);
        require(loops.size() == 2 && loops.get(1).blocks().containsAll(loops.get(0).blocks()),
                "nested natural loops are visited inside out");
        LoopOptimizer.run(f);
        require(f.blocks().get(0).instructions().stream()
                        .anyMatch(i -> i instanceof Binary b && b.operation() == BinaryOp.MUL),
                "expression invariant in both loops moves to the outer preheader");
    }

    private static void guardedCalls() {
        String prefix = """
                int g;
                int read(int x){return g+x;}
                int rec(int x){if(x==0)return 0;return rec(x/2)+x;}
                int main(){int n=get_int();int i=0;int r=0;
                """;
        for (boolean changesGlobal : List.of(false, true)) {
            Ir.Module module = IrPipeline.optimized().run(IrGeneratorTest.compile(prefix +
                    "while(i<n){r=r+rec(read(7));" + (changesGlobal ? "g=g+1;" : "") +
                    "i=i+1;}return r;}"));
            IrGeneratorTest.verifyOptimized(module);
            Function main = module.functions().get(2);
            ControlFlow flow = new ControlFlow(main);
            var loops = LoopOptimizer.naturalLoops(flow, main);
            require(loops.size() == 1, "the summation remains a loop");
            long inside = loops.get(0).blocks().stream().flatMap(b -> b.instructions().stream())
                    .filter(i -> i instanceof Call).count();
            require(inside == (changesGlobal ? 2 : 0), "only stable reads and dependent calls may leave the loop");
            require(main.blocks().get(0).instructions().stream().noneMatch(i -> i instanceof Call c
                    && !c.callee().name().equals("get_int")), "zero iterations must skip the calls");
        }
    }

    private static Function main(String source) {
        return IrGeneratorTest.compile(source).functions().get(0);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
