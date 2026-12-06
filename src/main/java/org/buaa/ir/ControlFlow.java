package org.buaa.ir;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.buaa.ir.Ir.*;

/** A snapshot of a function's CFG. Dominance and predecessors consider paths from entry. */
public final class ControlFlow {
    private final Map<BasicBlock, List<BasicBlock>> successors = new LinkedHashMap<>();
    private final Map<BasicBlock, List<BasicBlock>> predecessors = new HashMap<>();
    private final Map<BasicBlock, List<BasicBlock>> children = new HashMap<>();
    private final Map<BasicBlock, Integer> enter = new HashMap<>();
    private final Map<BasicBlock, Integer> leave = new HashMap<>();

    ControlFlow(Function function) {
        for (BasicBlock block : function.blocks()) {
            successors.put(block, targets(block));
            predecessors.put(block, new ArrayList<>());
            children.put(block, new ArrayList<>());
        }
        if (function.blocks().isEmpty()) return;
        BasicBlock entry = function.blocks().get(0);
        Map<BasicBlock, Integer> order = new HashMap<>();
        List<BasicBlock> reversePostorder = traverse(entry, successors, order, new HashMap<>());
        Collections.reverse(reversePostorder);
        for (int i = 0; i < reversePostorder.size(); i++) {
            BasicBlock block = reversePostorder.get(i);
            order.put(block, i);
            for (BasicBlock next : successors.get(block)) predecessors.get(next).add(block);
        }

        // The immediate dominator is the common ancestor of all reachable predecessors.
        // In reverse postorder at least one predecessor is known on the first traversal.
        Map<BasicBlock, BasicBlock> parent = new HashMap<>();
        parent.put(entry, entry);
        boolean changed;
        do {
            changed = false;
            for (int i = 1; i < reversePostorder.size(); i++) {
                BasicBlock block = reversePostorder.get(i);
                BasicBlock common = null;
                for (BasicBlock pred : predecessors.get(block)) {
                    if (!parent.containsKey(pred)) continue;
                    common = common == null ? pred : intersect(common, pred, parent, order);
                }
                if (parent.put(block, common) != common) changed = true;
            }
        } while (changed);
        for (BasicBlock block : reversePostorder) {
            if (block != entry) children.get(parent.get(block)).add(block);
        }
        traverse(entry, children, enter, leave);
    }

    List<BasicBlock> predecessors(BasicBlock block) { return predecessors.get(block); }
    List<BasicBlock> successors(BasicBlock block) { return successors.get(block); }
    List<BasicBlock> dominatorChildren(BasicBlock block) { return children.get(block); }
    Set<BasicBlock> reachable() { return Collections.unmodifiableSet(enter.keySet()); }

    boolean dominates(BasicBlock dominator, BasicBlock block) {
        return enter.containsKey(dominator) && enter.containsKey(block)
                && enter.get(dominator) <= enter.get(block) && leave.get(block) <= leave.get(dominator);
    }

    private static BasicBlock intersect(BasicBlock a, BasicBlock b, Map<BasicBlock, BasicBlock> parent,
                                        Map<BasicBlock, Integer> order) {
        while (a != b) {
            while (order.get(a) > order.get(b)) a = parent.get(a);
            while (order.get(b) > order.get(a)) b = parent.get(b);
        }
        return a;
    }

    public static List<BasicBlock> targets(BasicBlock block) {
        var instructions = block.instructions();
        if (instructions.isEmpty()) return List.of();
        Instruction term = instructions.get(instructions.size() - 1);
        if (term instanceof Jump jump) return List.of(jump.target());
        if (term instanceof Branch branch) {
            return branch.whenTrue() == branch.whenFalse() ? List.of(branch.whenTrue())
                    : List.of(branch.whenTrue(), branch.whenFalse());
        }
        return List.of();
    }

    private record Visit(BasicBlock block, Iterator<BasicBlock> edges) { }

    /** Iterative DFS keeps deeply nested CFGs off the Java call stack. */
    private static List<BasicBlock> traverse(BasicBlock root, Map<BasicBlock, List<BasicBlock>> edges,
                                             Map<BasicBlock, Integer> start, Map<BasicBlock, Integer> end) {
        List<BasicBlock> postorder = new ArrayList<>();
        var stack = new ArrayDeque<Visit>();
        start.put(root, 0);
        stack.push(new Visit(root, edges.get(root).iterator()));
        while (!stack.isEmpty()) {
            Visit current = stack.peek();
            if (current.edges().hasNext()) {
                BasicBlock next = current.edges().next();
                if (start.putIfAbsent(next, start.size()) == null) {
                    stack.push(new Visit(next, edges.get(next).iterator()));
                }
            } else {
                end.put(current.block(), start.size());
                postorder.add(stack.pop().block());
            }
        }
        return postorder;
    }
}
