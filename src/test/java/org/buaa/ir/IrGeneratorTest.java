package org.buaa.ir;

import org.buaa.ast.Ast;
import org.buaa.diagnostic.DiagnosticEngine;
import org.buaa.lexer.Lexer;
import org.buaa.parser.Parser;
import org.buaa.semantic.SemanticAnalyzer;

import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

import static org.buaa.ir.Ir.*;

public final class IrGeneratorTest {
    public static void main(String[] args) {
        Ir.Module chars = compile("""
                char next(char c){return c + (char)1;}
                int main(){char c=(char)get_int(); c=next(c); printf("%d %c\\n",(int)c,c); return 0;}
                """);
        String llvm = chars.llvm();
        require(llvm.contains("declare i8 @get_char()"), "runtime char ABI");
        require(llvm.contains("zext i8") && llvm.contains("trunc i32"), "unsigned char conversions and wraparound");
        require(llvm.contains("call void @put_int") && llvm.contains("call void @put_char")
                && llvm.contains("call void @put_string"), "printf lowering");

        Ir.Module storage = compile("""
                const int n=3;
                int values[3]={2};
                int change(int a[]){static int times; times=times+1; a[1]=times; return a[1];}
                int main(){int a[20]={1,2}; char text[5]="ab"; {int n=8; a[2]=n;}
                  printf("%d %s",change(a),text); return 0;}
                """);
        require(storage.globals().size() == 4, "globals, static local and format string storage");
        require(storage.llvm().contains("define i32 @change(i32*"), "array parameter ABI");
        Function main = storage.functions().get(1);
        require(main.blocks().size() >= 4, "large partial initialization uses a bounded zero-fill loop");
        for (BasicBlock b : main.blocks().subList(1, main.blocks().size())) {
            require(b.instructions().stream().noneMatch(i -> i instanceof Alloca), "allocas belong to entry");
        }

        Ir.Module flow = compile("""
                int side(){printf("side");return 1;}
                int main(){int i=0;
                  while(i<5){i=i+1; if(i==2 || side() && i!=3)continue;
                    switch(i){case 1:printf("one");case 3:break;default:printf("other");}
                    if(i==4)break;}
                  return 0;}
                """);
        Function caller = flow.functions().get(1);
        BasicBlock callBlock = caller.blocks().stream().filter(b -> b.instructions().stream()
                .anyMatch(i -> i instanceof Call c && c.callee().name().equals("side"))).findFirst().orElseThrow();
        require(!callBlock.equals(caller.blocks().get(0)), "short-circuit call must be conditional");
        require(caller.blocks().stream().anyMatch(b -> b.instructions().stream().anyMatch(i ->
                i instanceof Branch branch && (branch.whenTrue() == callBlock || branch.whenFalse() == callBlock))),
                "short-circuit right operand has a guarded incoming edge");

        compile("int main(){int a=" + "1+".repeat(12000) + "1; printf(\"%d\",a);return 0;}");
        compile("int main(){if(" + "1&&".repeat(12000) + "1)printf(\"yes\");return 0;}");
        Ir.Module original = compile("int main(){return 0;}");
        require(IrPipeline.unoptimized().run(original) == original, "empty pipeline preserves module");
        Ir.Module replacement = compile("int main(){return 0;}");
        require(new IrPipeline(List.of(ignored -> replacement)).run(original) == replacement, "pass replacement reaches backend");
        System.out.println("Passed LLVM IR generation checks (types, storage, control flow, long expressions, passes).");
    }

    public static Ir.Module compile(String source) {
        DiagnosticEngine diagnostics = new DiagnosticEngine();
        Ast.CompUnit ast = new Parser(new Lexer(source, diagnostics).tokenize(), diagnostics).parse();
        var semantic = new SemanticAnalyzer(diagnostics).analyze(ast);
        if (diagnostics.hasErrors()) throw new AssertionError("Invalid test program:\n" + source);
        Ir.Module module = new IrGenerator(semantic).generate(ast);
        verifyControlFlow(module);
        return module;
    }

    private static void verifyControlFlow(Ir.Module module) {
        for (Function function : module.functions()) {
            Set<BasicBlock> blocks = new HashSet<>(function.blocks());
            Set<String> values = new HashSet<>();
            for (Value parameter : function.parameters()) require(values.add(parameter.name()), "unique parameter names");
            for (BasicBlock block : blocks) {
                require(block.terminated(), "block must end in a terminator: " + block.name());
                for (int i = 0; i < block.instructions().size(); i++) {
                    Instruction instruction = block.instructions().get(i);
                    require(!instruction.terminator() || i == block.instructions().size() - 1, "terminator is last");
                    if (instruction.result() != null) require(values.add(instruction.result().name()), "SSA result is unique");
                    if (instruction instanceof Jump jump) require(blocks.contains(jump.target()), "jump target belongs to function");
                    if (instruction instanceof Branch branch) {
                        require(branch.condition().type().equals(Type.I1), "conditional branch uses i1");
                        require(blocks.contains(branch.whenTrue()) && blocks.contains(branch.whenFalse()), "branch targets belong to function");
                    }
                    if (instruction instanceof Load load) require(load.address().type().element().equals(load.result().type()), "load type");
                    if (instruction instanceof Store store) require(store.address().type().element().equals(store.value().type()), "store type");
                    if (instruction instanceof Return returned) require(function.signature().returnType().equals(
                            returned.value() == null ? Type.VOID : returned.value().type()), "return type");
                    if (instruction instanceof Call call) require(call.callee().parameterTypes().equals(
                            call.arguments().stream().map(Value::type).toList()), "call argument types");
                }
            }
        }
    }

    /** Loop cloning, motion and global substitution must maintain LLVM's definition-use dominance. */
    public static void verifyOptimized(Ir.Module module) {
        verifyControlFlow(module);
        for (Function function : module.functions()) {
            ControlFlow flow = new ControlFlow(function);
            require(flow.reachable().size() == function.blocks().size(), "unreachable block after cleanup");
            record Definition(BasicBlock block, int position) { }
            var definitions = new HashMap<Value, Definition>();
            Set<String> labels = new HashSet<>();
            for (BasicBlock block : function.blocks()) {
                require(labels.add(block.name()), "duplicate block label");
                for (int index = 0; index < block.instructions().size(); index++) {
                    Value value = block.instructions().get(index).result();
                    if (value != null) definitions.put(value, new Definition(block, index));
                }
            }
            for (BasicBlock block : function.blocks()) {
                for (int index = 0; index < block.instructions().size(); index++) {
                    for (Value value : IrOps.operands(block.instructions().get(index))) {
                        if (!value.name().startsWith("%") || function.parameters().contains(value)) continue;
                        Definition definition = definitions.get(value);
                        require(definition != null && flow.dominates(definition.block(), block)
                                        && (definition.block() != block || definition.position() < index),
                                value.name() + " does not dominate its use in " + function.signature().name() + "/" + block.name());
                    }
                }
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
