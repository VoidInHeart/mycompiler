package org.buaa.ir;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.buaa.ir.Ir.*;

/** Transitive effects for direct calls. Only scalar globals whose address never escapes are tracked. */
final class FunctionEffects {
    static final FunctionEffects UNKNOWN = new FunctionEffects();
    private final Set<Value> globals = new HashSet<>();
    private final Map<Signature, Summary> summaries = new HashMap<>();

    private static final class Summary {
        final Set<Value> reads = new HashSet<>();
        final Set<Value> writes = new HashSet<>();
        final Set<Signature> calls = new HashSet<>();
        boolean external;
    }

    private FunctionEffects() { }

    static FunctionEffects analyze(Ir.Module module) {
        FunctionEffects effects = new FunctionEffects();
        for (Global global : module.globals()) {
            if (global.objectType().kind() != Kind.ARRAY) effects.globals.add(global.address());
        }
        for (Function function : module.functions()) {
            for (BasicBlock block : function.blocks()) {
                for (Instruction i : block.instructions()) {
                    if (i instanceof Store s) effects.globals.remove(s.value());
                    else if (!(i instanceof Load)) effects.globals.removeAll(IrOps.operands(i));
                }
            }
        }
        for (Function function : module.functions()) {
            Summary summary = new Summary();
            effects.summaries.put(function.signature(), summary);
            Set<Value> slots = IrOps.privateScalars(function);
            for (BasicBlock block : function.blocks()) {
                for (Instruction i : block.instructions()) {
                    if (i instanceof Call call) summary.calls.add(call.callee());
                    if (i instanceof Load load && !slots.contains(load.address())) {
                        if (effects.globals.contains(load.address())) summary.reads.add(load.address());
                        else summary.external = true;
                    }
                    if (i instanceof Store store && !slots.contains(store.address())) {
                        if (effects.globals.contains(store.address())) summary.writes.add(store.address());
                        else summary.external = true;
                    }
                }
            }
        }
        // Union to a fixed point, including self-recursion and mutually recursive callees.
        boolean changed;
        do {
            changed = false;
            for (Summary caller : effects.summaries.values()) {
                boolean external = caller.external;
                for (Signature signature : caller.calls) {
                    Summary callee = effects.summaries.get(signature);
                    if (callee == null) {
                        caller.external = true;
                        changed |= caller.writes.addAll(effects.globals);
                    } else {
                        caller.external |= callee.external;
                        changed |= caller.reads.addAll(callee.reads);
                        changed |= caller.writes.addAll(callee.writes);
                    }
                }
                changed |= external != caller.external;
            }
        } while (changed);
        return effects;
    }

    boolean scalar(Value address) { return globals.contains(address); }

    Set<Value> writes(Call call) {
        Summary s = summaries.get(call.callee());
        return s == null ? globals : s.writes;
    }

    boolean reusable(Call call) {
        Summary s = summaries.get(call.callee());
        return s != null && !s.external && s.writes.isEmpty() && s.reads.isEmpty();
    }

    boolean invariant(Call call, Set<Value> written) {
        Summary s = summaries.get(call.callee());
        return s != null && !s.external && s.writes.isEmpty() && Collections.disjoint(s.reads, written);
    }
}
