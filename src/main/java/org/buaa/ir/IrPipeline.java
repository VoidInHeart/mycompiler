package org.buaa.ir;

import java.util.List;
import java.util.Objects;

/** Empty by default; add constant propagation, CFG simplification or mem2reg here later. */
public final class IrPipeline {
    private final List<IrPass> passes;
    public IrPipeline(List<IrPass> passes) { this.passes = List.copyOf(passes); }
    public static IrPipeline unoptimized() { return new IrPipeline(List.of()); }
    public Ir.Module run(Ir.Module module) {
        for (IrPass pass : passes) module = Objects.requireNonNull(pass.run(module), "Pass returned null");
        return module;
    }
}
