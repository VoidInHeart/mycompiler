package org.buaa.ir;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Both LLVM output and machine code consume the same post-pass module. */
public final class IrPipeline {
    private final List<IrPass> passes;
    public IrPipeline(List<IrPass> passes) { this.passes = List.copyOf(passes); }
    public static IrPipeline unoptimized() { return new IrPipeline(List.of()); }
    public static IrPipeline optimized() { return new IrPipeline(List.of(IrPipeline::optimize)); }

    private static Ir.Module optimize(Ir.Module module) {
        Map<Ir.Value, Ir.Value> constants = new HashMap<>();
        for (Ir.Global global : module.globals()) {
            if (global.constant() && global.objectType().kind() != Ir.Kind.ARRAY) {
                int initial = global.initializers().isEmpty() ? 0 : global.initializers().get(0);
                constants.put(global.address(), Ir.Value.constant(global.objectType(), initial));
            }
        }
        FunctionEffects effects = FunctionEffects.analyze(module);
        for (Ir.Function function : module.functions()) {
            ScalarOptimizer.run(function, constants, effects);
            boolean changed = LoopOptimizer.run(function, effects);
            changed |= InductionOptimizer.run(function);
            if (changed) ScalarOptimizer.run(function, constants, effects);
            if (LoopOptimizer.unrollGroups(function)) ScalarOptimizer.run(function, constants, effects);
            if (LoopOptimizer.hoistCalls(function, effects)) ScalarOptimizer.run(function, constants, effects);
            if (LoopOptimizer.optimizeBackedges(function)) ScalarOptimizer.run(function, constants, effects);
            if (RecursiveExpansion.run(function, effects)) ScalarOptimizer.run(function, constants, effects);
        }
        return module;
    }

    public Ir.Module run(Ir.Module module) {
        for (IrPass pass : passes) module = Objects.requireNonNull(pass.run(module), "Pass returned null");
        return module;
    }
}
