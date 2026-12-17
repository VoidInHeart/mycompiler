package org.buaa.ir;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.buaa.ir.Ir.*;

public final class ScalarOptimizerTest {
    public static void main(String[] args) {
        propagationAndLiveness();
        commonExpressions();
        memoryAndCalls();
        interproceduralEffects();
        integerSemantics();
        powerOfTwoDivision();
        System.out.println("Passed scalar optimization checks.");
    }

    private static void propagationAndLiveness() {
        Function join = optimized("""
                int main(){int a; int b=1;
                  if(get_int()) a=b+3; else a=4;
                  b=get_int(); return a*8+0;}
                """);
        require(returns(join, 32), "equal incoming values must expose a constant return");
        require(count(join, i -> i instanceof Alloca || i instanceof Store || i instanceof Load) == 0,
                "folded and unread locals should disappear");
        require(count(join, i -> i instanceof Call) == 2, "unused input result must still consume input");

        Function unequal = optimized("int main(){int a=1; if(get_int()) a=2; return a;}");
        require(count(unequal, i -> i instanceof Load) == 1, "different incoming stores must survive a join");
        Function guarded = optimized("int main(){int c=2; if(c-2 && get_int())return 1; return c;}");
        require(returns(guarded, 2) && count(guarded, i -> i instanceof Call) == 0,
                "an unreachable short-circuit operand must not execute");

        Function loop = optimized("int main(){int x=0; int dead=2; while(x<5){x=x+1; dead=dead*3;} return x;}");
        require(count(loop, i -> i instanceof Branch) == 1 && count(loop, i -> i instanceof Load) > 0,
                "a backedge update invalidates the initial constant");
        require(count(loop, i -> i instanceof Binary b && b.operation() == BinaryOp.MUL) == 0,
                "unobservable cyclic recurrence must disappear");
        Function bound = optimized("int main(){int n=10; int i=0; while(i<n){put_int(i);i=i+1;} return i;}");
        require(count(bound, i -> i instanceof Compare c && c.right().equals(Value.constant(Type.I32, 10))) == 1,
                "loading an invariant bound must preserve its constant value on the backedge");
    }

    private static void commonExpressions() {
        Function main = optimized("""
                int main(){int x=get_int(); int y=get_int(); int a=x+y;
                  if(x) printf("%d",y+x); return a+(x+y);}
                """);
        require(count(main, i -> i instanceof Binary b && b.operation() == BinaryOp.ADD) == 2,
                "commuted expressions reuse a dominating add locally and in successor blocks");
        Function siblings = optimized("""
                int main(){int x=get_int(); int y=get_int();
                  if(x) return x+y; else return y+x; return 0;}
                """);
        require(count(siblings, i -> i instanceof Binary) == 2,
                "an SSA definition in one sibling cannot be reused in the other");
        Function product = optimized("int main(){int x=get_int(); return (x-0)*8;}");
        require(count(product, i -> i instanceof Binary b && b.operation() == BinaryOp.SHL
                && b.right().name().equals("3")) == 1, "multiplication by eight becomes a three-bit shift");
        Function offsets = optimized("int main(){int x=get_int(); return (x-2)+(3+4);}");
        require(count(offsets, i -> i instanceof Binary b && b.operation() == BinaryOp.ADD
                && b.right().name().equals("5")) == 1 && count(offsets, i -> i instanceof Binary) == 1,
                "successive offsets combine into one wrapping add");
    }

    private static void memoryAndCalls() {
        Ir.Module globals = IrGeneratorTest.compile("const int n=4; int main(){return n+n;}");
        Global n = globals.globals().get(0);
        Function main = globals.functions().get(0);
        ScalarOptimizer.run(main, Map.of(n.address(), Value.constant(Type.I32, 4)));
        require(returns(main, 8), "read-only global scalar folded");
        Function writes = optimized("""
                int g; int set(){g=4;return 0;}
                int main(){g=3;set();return g;}
                """);
        require(count(writes, i -> i instanceof Load) == 1 && count(writes, i -> i instanceof Call) == 1,
                "call can clobber a global");
        Function alias = IrGeneratorTest.compile("""
                int f(int x[], int y[]){x[0]=3; y[0]=4; return x[0];}
                int main(){int a[2];return f(a,a);}
                """).functions().get(0);
        ScalarOptimizer.run(alias);
        require(count(alias, i -> i instanceof Load) == 1 && count(alias, i -> i instanceof Store) == 2,
                "array parameters can alias");
    }

    private static void integerSemantics() {
        require(returns(optimized("int main(){return -7/4;}"), -1), "division truncates toward zero");
        require(returns(optimized("int main(){return -7%4;}"), -3), "remainder keeps dividend sign");
        require(returns(optimized("int main(){return (int)(char)(255+1);}"), 0), "char wraps to eight bits");
        require(returns(optimized("int main(){return 2147483647+1;}"), Integer.MIN_VALUE), "i32 wraps");
        Function zero = optimized("int main(){return 3/0;}");
        require(count(zero, i -> i instanceof Binary b && b.operation() == BinaryOp.SDIV) == 1,
                "division by zero is left intact");
        Function overflow = optimized("int main(){return (-2147483647-1)/-1;}");
        require(count(overflow, i -> i instanceof Binary b && b.operation() == BinaryOp.SDIV) == 1,
                "overflowing signed division is left intact");
    }

    private static void interproceduralEffects() {
        Ir.Module module = IrPipeline.optimized().run(IrGeneratorTest.compile("""
                int g;
                int rec(int x){if(x==0)return 1;return rec(x/2)+x;}
                int read(){return g;}
                int set(){g=g+1;return g;}
                int relay(){return set();}
                int input(){return get_int();}
                int fetch(int a[]){return a[0];}
                int main(){int a[1]={1};int n=get_int();int r=rec(n);int b=fetch(a);
                  g=6;int first=read();relay();relay();int second=read();a[0]=2;
                  return r+rec(n)+input()+input()+first+second+b+fetch(a)+g;}
                """));
        IrGeneratorTest.verifyOptimized(module);
        Function main = module.functions().get(module.functions().size() - 1);
        require(count(main, i -> i instanceof Call c && c.callee().name().equals("rec")) == 1,
                "identical recursive calls with no memory dependencies share a result");
        for (String name : List.of("read", "relay", "input", "fetch")) {
            require(count(main, i -> i instanceof Call c && c.callee().name().equals(name)) == 2,
                    "do not reuse calls involving mutable data or I/O: " + name);
        }
        require(count(main, i -> i instanceof Load l && l.address().name().startsWith("@")) == 1,
                "a transitive write invalidates global facts");
    }

    private static void powerOfTwoDivision() {
        Function chain = optimized("int main(){return ((int)get_char())/8%4;}");
        require(count(chain, i -> i instanceof Binary) == 2, "logical shift result is nonnegative");
        for (String op : List.of("/", "%")) {
            Function positive = optimized("int main(){return ((int)get_char())" + op + "8;}");
            BinaryOp expected = op.equals("/") ? BinaryOp.LSHR : BinaryOp.AND;
            require(count(positive, i -> i instanceof Binary b && b.operation() == expected) == 1
                    && count(positive, i -> i instanceof Binary) == 1, "unsigned char needs no sign correction");
            for (int divisor : List.of(2, 8, 1 << 30)) {
                for (int x : List.of(Integer.MIN_VALUE, Integer.MIN_VALUE + 1, -9, -8, -1, 0, 7, 8, Integer.MAX_VALUE)) {
                    Function f = optimized("int main(){return get_int()" + op + divisor + ";}");
                    require(count(f, i -> i instanceof Binary b && (b.operation() == BinaryOp.SDIV
                            || b.operation() == BinaryOp.SREM)) == 0, "runtime dividend reduced to shifts");
                    // Specialize the already transformed program to an input and evaluate its integer operations.
                    List<Instruction> body = f.blocks().get(0).instructions();
                    Value input = body.stream().filter(i -> i instanceof Call).findFirst().orElseThrow().result();
                    body.replaceAll(i -> IrOps.rewrite(i, v -> v.equals(input) ? Value.constant(Type.I32, x) : v));
                    ScalarOptimizer.run(f);
                    require(returns(f, op.equals("/") ? x / divisor : x % divisor), x + op + divisor);
                }
            }
        }
    }

    private static Function optimized(String source) {
        List<Function> functions = IrGeneratorTest.compile(source).functions();
        Function main = functions.get(functions.size() - 1);
        ScalarOptimizer.run(main);
        require(!ScalarOptimizer.run(main), "optimizer should reach a fixed point");
        return main;
    }

    private static long count(Function f, Predicate<Instruction> predicate) {
        return f.blocks().stream().flatMap(b -> b.instructions().stream()).filter(predicate).count();
    }

    private static boolean returns(Function f, int result) {
        return count(f, i -> i instanceof Return r && Value.constant(Type.I32, result).equals(r.value())) > 0;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
