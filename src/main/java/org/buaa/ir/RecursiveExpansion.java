package org.buaa.ir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.buaa.ir.Ir.*;

/** Inline a bounded number of levels of small, single-site scalar recursion. */
final class RecursiveExpansion {
    private static final int BUDGET = 96;
    private static final int MAX_COPIES = 2;

    private RecursiveExpansion() { }

    static boolean run(Function function, FunctionEffects effects) {
        if (!function.signature().returnType().equals(Type.I32)) return false;
        Map<BasicBlock, List<Instruction>> template = new LinkedHashMap<>();
        BasicBlock site = null;
        int cost = 0;
        for (BasicBlock block : function.blocks()) {
            cost += block.instructions().size();
            if (cost > BUDGET) return false;
            for (Instruction i : block.instructions()) {
                if (i instanceof Load || i instanceof Store || i instanceof Alloca) return false;
                if (i instanceof Call call && call.callee().equals(function.signature())) {
                    if (site != null || call.result() == null || !effects.reusable(call)) return false;
                    site = block;
                }
            }
            template.put(block, List.copyOf(block.instructions()));
        }
        if (site == null) return false;
        int copies = Math.min(MAX_COPIES, BUDGET / cost);
        for (int i = 0; i < copies; i++) site = expand(function, site, template);
        return true;
    }

    private static BasicBlock expand(Function function, BasicBlock site,
                                     Map<BasicBlock, List<Instruction>> template) {
        List<Instruction> code = site.instructions();
        int pos = 0;
        while (!(code.get(pos) instanceof Call recursive && recursive.callee().equals(function.signature()))) pos++;
        Map<Value, Value> values = new HashMap<>();
        for (int i = 0; i < function.parameters().size(); i++) {
            values.put(function.parameters().get(i), recursive.arguments().get(i));
        }
        // Allocate names first: block list order need not be dominance order.
        Map<BasicBlock, BasicBlock> blocks = new LinkedHashMap<>();
        for (var entry : template.entrySet()) {
            blocks.put(entry.getKey(), function.block());
            for (Instruction i : entry.getValue()) {
                if (i.result() != null) values.put(i.result(), function.temporary(i.result().type()));
            }
        }
        BasicBlock resume = function.block();
        // Put the clone and continuation at the call site so both edges can fall through.
        List<BasicBlock> order = function.blocks();
        Collections.rotate(order.subList(order.indexOf(site) + 1, order.size()), blocks.size() + 1);
        resume.instructions().addAll(code.subList(pos + 1, code.size()));
        code.subList(pos, code.size()).clear();
        site.add(new Jump(blocks.get(function.blocks().get(0))));
        Value slot = function.allocate(Type.I32);
        resume.instructions().add(0, new Load(recursive.result(), slot));

        BasicBlock next = null;
        for (var entry : template.entrySet()) {
            BasicBlock target = blocks.get(entry.getKey());
            for (Instruction i : entry.getValue()) {
                Instruction clone = IrOps.rewrite(i, v -> values.getOrDefault(v, v));
                if (clone instanceof Return r) {
                    target.add(new Store(r.value(), slot));
                    target.add(new Jump(resume));
                } else if (clone instanceof Jump j) target.add(new Jump(blocks.get(j.target())));
                else if (clone instanceof Branch b) {
                    target.add(new Branch(b.condition(), blocks.get(b.whenTrue()), blocks.get(b.whenFalse())));
                } else {
                    if (clone instanceof Call c && c.callee().equals(function.signature())) next = target;
                    target.add(IrOps.withResult(clone, values.get(i.result())));
                }
            }
        }
        return next;
    }
}
