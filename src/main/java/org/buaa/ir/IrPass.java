package org.buaa.ir;

/** A pass may transform or replace the module before instruction selection. */
@FunctionalInterface
public interface IrPass {
    Ir.Module run(Ir.Module module);
}
