package org.buaa.ir;

import org.buaa.ast.Ast;
import org.buaa.lexer.TokenType;
import org.buaa.semantic.SemanticResult;
import org.buaa.semantic.Symbol;
import org.buaa.semantic.ValueType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.buaa.ir.Ir.*;

/** Lowers a successfully checked AST into memory-based LLVM IR with explicit control flow. */
public final class IrGenerator {
    private record Visit(Ast.Expr expression, boolean finish) { }
    private record Condition(Ast.Expr expression, BasicBlock start, BasicBlock yes, BasicBlock no) { }
    private final SemanticResult semantic;
    private final Ir.Module module = new Ir.Module();
    private final Map<Symbol, Value> addresses = new IdentityHashMap<>();
    private final Map<String, Signature> runtime = new LinkedHashMap<>();
    private final Map<String, Value> strings = new LinkedHashMap<>();
    private final Deque<BasicBlock> breakTargets = new ArrayDeque<>();
    private final Deque<BasicBlock> continueTargets = new ArrayDeque<>();
    private Function function;
    private BasicBlock current;

    public IrGenerator(SemanticResult semantic) {
        this.semantic = semantic;
        declare("get_char", Type.I8);
        declare("get_int", Type.I32);
        declare("get_string", Type.VOID, Type.I8.pointer(), Type.I32);
        declare("put_int", Type.VOID, Type.I32);
        declare("put_char", Type.VOID, Type.I8);
        declare("put_string", Type.VOID, Type.I8.pointer());
    }

    public Ir.Module generate(Ast.CompUnit unit) {
        for (var slot : semantic.staticStorage()) {
            Symbol symbol = slot.symbol();
            Type type = objectType(symbol);
            Value address = new Value(type.pointer(), "@g" + module.globals().size() + "_" + symbol.name());
            addresses.put(symbol, address);
            module.globals().add(new Global(address, type, symbol.isConstant(), symbol.initialValue().explicitValues()));
        }
        for (Ast.Function definition : unit.functions()) generateFunction(definition);
        generateFunction(unit.mainFunction());
        return module;
    }

    private void declare(String name, Type result, Type... parameters) {
        Signature signature = new Signature(name, result, List.of(parameters));
        runtime.put(name, signature);
        module.declarations().add(signature);
    }

    private static Type type(ValueType type) {
        return switch (type) {
            case INT -> Type.I32;
            case CHAR -> Type.I8;
            case INT_ARRAY -> Type.I32.pointer();
            case CHAR_ARRAY -> Type.I8.pointer();
            case VOID -> Type.VOID;
            default -> throw new IllegalArgumentException("Invalid code generation type: " + type);
        };
    }

    private static Type objectType(Symbol symbol) {
        Type element = type(symbol.type().elementType());
        return symbol.type().isArray() ? element.array(symbol.arrayLength()) : element;
    }

    private static Signature signature(Symbol symbol) {
        return new Signature(symbol.name(), type(symbol.type()), symbol.parameterTypes().stream()
                .map(IrGenerator::type).toList());
    }

    private void generateFunction(Ast.Function definition) {
        function = new Function(signature(semantic.symbolOf(definition)));
        module.functions().add(function);
        current = function.block();
        for (int i = 0; i < definition.parameters().size(); i++) {
            Symbol symbol = semantic.symbolOf(definition.parameters().get(i));
            Value parameter = function.parameters().get(i);
            if (symbol.type().isArray()) {
                addresses.put(symbol, parameter);
            } else {
                Value address = function.allocate(parameter.type());
                addresses.put(symbol, address);
                emit(new Store(parameter, address));
            }
        }
        block(definition.body());
        if (!current.terminated()) {
            Type returnType = function.signature().returnType();
            emit(new Return(returnType.equals(Type.VOID) ? null : Value.constant(returnType, 0)));
        }
    }

    private void block(Ast.Block block) {
        for (Ast.BlockItem item : block.items()) {
            if (current.terminated()) break;
            if (item instanceof Ast.Declaration declaration) declaration(declaration);
            else statement((Ast.Stmt) item);
        }
    }

    private void declaration(Ast.Declaration declaration) {
        for (Ast.Definition definition : declaration.definitions()) {
            Symbol symbol = semantic.symbolOf(definition);
            if (symbol.kind() == Symbol.Kind.STATIC_VARIABLE) continue;
            Value address = function.allocate(objectType(symbol));
            addresses.put(symbol, address);
            Ast.Initializer initializer = definition.initializer();
            if (initializer == null) continue;
            if (!symbol.type().isArray()) {
                Value value = initializer instanceof Ast.ExprInitializer scalar ? expression(scalar.expression())
                        : Value.constant(type(symbol.type()), symbol.initialValue().valueAt(0));
                emit(new Store(value, address));
                continue;
            }
            int count = 0;
            Type element = type(symbol.type().elementType());
            if (initializer instanceof Ast.ListInitializer list) {
                for (Ast.Expr item : list.elements()) {
                    if (count >= symbol.arrayLength()) break;
                    Value value = expression(item);
                    emit(new Store(value, gep(address, integer(count++))));
                }
            } else {
                for (int value : symbol.initialValue().explicitValues()) {
                    emit(new Store(Value.constant(element, value), gep(address, integer(count++))));
                }
            }
            zeroTail(address, element, count, symbol.arrayLength());
        }
    }

    private void zeroTail(Value address, Type element, int start, int length) {
        if (length - start <= 8) {
            for (int i = start; i < length; i++) emit(new Store(Value.constant(element, 0), gep(address, integer(i))));
            return;
        }
        // Keep large partial initializations compact without requiring a target-specific memset intrinsic.
        Value cursor = function.allocate(Type.I32);
        emit(new Store(integer(start), cursor));
        BasicBlock test = function.block(), body = function.block(), end = function.block();
        jump(test);
        current = test;
        Value index = load(cursor);
        emit(new Branch(compare(Predicate.SLT, index, integer(length)), body, end));
        current = body;
        emit(new Store(Value.constant(element, 0), gep(address, index)));
        emit(new Store(binary(BinaryOp.ADD, index, integer(1)), cursor));
        jump(test);
        current = end;
    }

    private void statement(Ast.Stmt statement) {
        if (current.terminated()) return;
        if (statement instanceof Ast.Block block) block(block);
        else if (statement instanceof Ast.Assignment assignment) {
            Value address = address(assignment.target(), assignment.target().index() == null
                    ? null : expression(assignment.target().index()));
            emit(new Store(expression(assignment.value()), address));
        } else if (statement instanceof Ast.ExprStmt expr) {
            if (expr.expression() != null) expression(expr.expression());
        } else if (statement instanceof Ast.IfStmt branch) {
            BasicBlock yes = function.block(), end = function.block();
            BasicBlock no = branch.elseBranch() == null ? end : function.block();
            condition(branch.condition(), yes, no);
            current = yes;
            statement(branch.thenBranch());
            jump(end);
            if (branch.elseBranch() != null) {
                current = no;
                statement(branch.elseBranch());
                jump(end);
            }
            current = end;
        } else if (statement instanceof Ast.WhileStmt loop) {
            BasicBlock test = function.block(), body = function.block(), end = function.block();
            jump(test);
            current = test;
            condition(loop.condition(), body, end);
            breakTargets.push(end);
            continueTargets.push(test);
            current = body;
            statement(loop.body());
            jump(test);
            continueTargets.pop();
            breakTargets.pop();
            current = end;
        } else if (statement instanceof Ast.SwitchStmt selection) {
            selection(selection);
        } else if (statement instanceof Ast.BreakStmt) {
            jump(breakTargets.getFirst());
        } else if (statement instanceof Ast.ContinueStmt) {
            jump(continueTargets.getFirst());
        } else if (statement instanceof Ast.ReturnStmt returned) {
            emit(new Return(returned.value() == null ? null : expression(returned.value())));
        } else if (statement instanceof Ast.PrintfStmt printf) {
            printf(printf);
        } else throw new IllegalArgumentException("Unknown statement: " + statement.getClass());
    }

    private void selection(Ast.SwitchStmt selection) {
        Value value = promote(expression(selection.expression()));
        BasicBlock end = function.block();
        List<BasicBlock> labels = new ArrayList<>();
        BasicBlock defaultTarget = end;
        for (Ast.CaseClause clause : selection.cases()) {
            BasicBlock label = function.block();
            labels.add(label);
            if (clause.value() == null) defaultTarget = label;
        }
        for (int i = 0; i < selection.cases().size(); i++) {
            Ast.CaseClause clause = selection.cases().get(i);
            if (clause.value() == null) continue;
            BasicBlock next = function.block();
            Value number = integer(semantic.expressionInfo(clause.value()).constantValue());
            emit(new Branch(compare(Predicate.EQ, value, number), labels.get(i), next));
            current = next;
        }
        jump(defaultTarget);
        breakTargets.push(end);
        for (int i = 0; i < labels.size(); i++) {
            current = labels.get(i);
            for (Ast.Stmt statement : selection.cases().get(i).statements()) statement(statement);
            jump(i + 1 < labels.size() ? labels.get(i + 1) : end);
        }
        breakTargets.pop();
        current = end;
    }

    private void printf(Ast.PrintfStmt printf) {
        // Evaluate all arguments left to right before the first output call.
        List<Value> arguments = printf.arguments().stream().map(this::expression).toList();
        String format = printf.format().text();
        StringBuilder literal = new StringBuilder();
        int argument = 0;
        for (int i = 1; i < format.length() - 1; i++) {
            char ch = format.charAt(i);
            if (ch == '%' && i + 1 < format.length() - 1 && "dcs".indexOf(format.charAt(i + 1)) >= 0) {
                printLiteral(literal);
                String name = switch (format.charAt(++i)) {
                    case 'd' -> "put_int";
                    case 'c' -> "put_char";
                    default -> "put_string";
                };
                call(runtime.get(name), List.of(arguments.get(argument++)));
            } else {
                if (ch == '\\') ch = escape(format.charAt(++i));
                literal.append(ch);
            }
        }
        printLiteral(literal);
    }

    private void printLiteral(StringBuilder text) {
        if (text.isEmpty()) return;
        String key = text.toString();
        Value address = strings.get(key);
        if (address == null) {
            List<Integer> bytes = new ArrayList<>();
            for (int i = 0; i < key.length(); i++) bytes.add((int) key.charAt(i) & 255);
            bytes.add(0);
            Type type = Type.I8.array(bytes.size());
            address = new Value(type.pointer(), "@.str." + strings.size());
            module.globals().add(new Global(address, type, true, bytes));
            strings.put(key, address);
        }
        call(runtime.get("put_string"), List.of(gep(address, integer(0))));
        text.setLength(0);
    }

    private static char escape(char ch) {
        return switch (ch) {
            case 'n' -> '\n'; case 't' -> '\t'; case 'r' -> '\r'; case '0' -> 0;
            case '\\' -> '\\'; case '\'' -> '\'';
            default -> throw new IllegalArgumentException("Unsupported escape: " + ch);
        };
    }

    /** Explicit postorder stack also handles the long left-associative expressions accepted by the frontend. */
    private Value expression(Ast.Expr root) {
        Map<Ast.Expr, Value> values = new IdentityHashMap<>();
        Deque<Visit> pending = new ArrayDeque<>();
        pending.push(new Visit(root, false));
        while (!pending.isEmpty()) {
            Visit visit = pending.pop();
            Ast.Expr expr = visit.expression();
            if (visit.finish()) {
                values.put(expr, finishExpression(expr, values));
                continue;
            }
            if (expr instanceof Ast.BinaryExpr binary && (binary.operator().type() == TokenType.AND
                    || binary.operator().type() == TokenType.OR)) {
                values.put(expr, booleanValue(expr));
                continue;
            }
            pending.push(new Visit(expr, true));
            if (expr instanceof Ast.BinaryExpr binary) {
                pending.push(new Visit(binary.right(), false));
                pending.push(new Visit(binary.left(), false));
            } else if (expr instanceof Ast.UnaryExpr unary) pending.push(new Visit(unary.operand(), false));
            else if (expr instanceof Ast.CastExpr cast) pending.push(new Visit(cast.operand(), false));
            else if (expr instanceof Ast.GroupExpr group) pending.push(new Visit(group.expression(), false));
            else if (expr instanceof Ast.LValue value && value.index() != null) pending.push(new Visit(value.index(), false));
            else if (expr instanceof Ast.CallExpr call) {
                for (int i = call.arguments().size() - 1; i >= 0; i--) pending.push(new Visit(call.arguments().get(i), false));
            }
        }
        return values.get(root);
    }

    private Value finishExpression(Ast.Expr expr, Map<Ast.Expr, Value> values) {
        if (expr instanceof Ast.NumberLiteral) {
            var info = semantic.expressionInfo(expr);
            return Value.constant(type(info.type()), info.constantValue());
        }
        if (expr instanceof Ast.GroupExpr group) return values.get(group.expression());
        if (expr instanceof Ast.LValue value) {
            Symbol symbol = semantic.symbolOf(value);
            Value address = address(value, value.index() == null ? null : values.get(value.index()));
            if (value.index() == null && symbol.type().isArray()) {
                return symbol.kind() == Symbol.Kind.PARAMETER ? address : gep(address, integer(0));
            }
            return load(address);
        }
        if (expr instanceof Ast.CallExpr call) {
            Symbol symbol = semantic.symbolOf(call);
            Signature callee = symbol.isRuntimeFunction()
                    ? runtime.get(symbol.name().equals("put_str") ? "put_string" : symbol.name()) : signature(symbol);
            return call(callee, call.arguments().stream().map(values::get).toList());
        }
        if (expr instanceof Ast.CastExpr cast) return convert(values.get(cast.operand()), type(semantic.expressionInfo(expr).type()));
        if (expr instanceof Ast.UnaryExpr unary) {
            Value operand = values.get(unary.operand());
            return switch (unary.operator().type()) {
                case PLUS -> operand;
                case MINU -> convert(binary(BinaryOp.SUB, integer(0), promote(operand)), operand.type());
                case NOT -> convert(compare(Predicate.EQ, operand, Value.constant(operand.type(), 0)), Type.I32);
                default -> throw new IllegalArgumentException("Unknown unary operator");
            };
        }
        if (expr instanceof Ast.BinaryExpr binary) {
            Value left = promote(values.get(binary.left())), right = promote(values.get(binary.right()));
            Type resultType = type(semantic.expressionInfo(expr).type());
            Value result = switch (binary.operator().type()) {
                case PLUS -> binary(BinaryOp.ADD, left, right);
                case MINU -> binary(BinaryOp.SUB, left, right);
                case MULT -> binary(BinaryOp.MUL, left, right);
                case DIV -> binary(BinaryOp.SDIV, left, right);
                case MOD -> binary(BinaryOp.SREM, left, right);
                case LSS -> compare(Predicate.SLT, left, right);
                case LEQ -> compare(Predicate.SLE, left, right);
                case GRE -> compare(Predicate.SGT, left, right);
                case GEQ -> compare(Predicate.SGE, left, right);
                case EQL -> compare(Predicate.EQ, left, right);
                case NEQ -> compare(Predicate.NE, left, right);
                default -> throw new IllegalArgumentException("Unknown binary operator");
            };
            return convert(result, resultType);
        }
        throw new IllegalArgumentException("Unknown expression: " + expr.getClass());
    }

    private void condition(Ast.Expr expression, BasicBlock yes, BasicBlock no) {
        Deque<Condition> pending = new ArrayDeque<>();
        pending.push(new Condition(expression, current, yes, no));
        while (!pending.isEmpty()) {
            Condition condition = pending.pop();
            current = condition.start();
            Ast.Expr expr = condition.expression();
            if (expr instanceof Ast.GroupExpr group) {
                pending.push(new Condition(group.expression(), current, condition.yes(), condition.no()));
            } else if (expr instanceof Ast.BinaryExpr binary && binary.operator().type() == TokenType.AND) {
                BasicBlock right = function.block();
                pending.push(new Condition(binary.right(), right, condition.yes(), condition.no()));
                pending.push(new Condition(binary.left(), current, right, condition.no()));
            } else if (expr instanceof Ast.BinaryExpr binary && binary.operator().type() == TokenType.OR) {
                BasicBlock right = function.block();
                pending.push(new Condition(binary.right(), right, condition.yes(), condition.no()));
                pending.push(new Condition(binary.left(), current, condition.yes(), right));
            } else if (expr instanceof Ast.UnaryExpr unary && unary.operator().type() == TokenType.NOT) {
                pending.push(new Condition(unary.operand(), current, condition.no(), condition.yes()));
            } else {
                Value value = expression(expr);
                emit(new Branch(compare(Predicate.NE, value, Value.constant(value.type(), 0)), condition.yes(), condition.no()));
            }
        }
    }

    private Value booleanValue(Ast.Expr expression) {
        Value slot = function.allocate(Type.I32);
        BasicBlock yes = function.block(), no = function.block(), end = function.block();
        condition(expression, yes, no);
        current = yes;
        emit(new Store(integer(1), slot));
        jump(end);
        current = no;
        emit(new Store(integer(0), slot));
        jump(end);
        current = end;
        return load(slot);
    }

    private Value address(Ast.LValue value, Value index) {
        Value address = addresses.get(semantic.symbolOf(value));
        return index == null ? address : gep(address, index);
    }

    private Value gep(Value base, Value index) {
        Type element = base.type().element();
        if (element.kind() == Kind.ARRAY) element = element.element();
        Value result = function.temporary(element.pointer());
        emit(new Gep(result, base, index));
        return result;
    }

    private Value load(Value address) {
        Value result = function.temporary(address.type().element());
        emit(new Load(result, address));
        return result;
    }

    private Value binary(BinaryOp operation, Value left, Value right) {
        Value result = function.temporary(left.type());
        emit(new Binary(result, operation, left, right));
        return result;
    }

    private Value compare(Predicate predicate, Value left, Value right) {
        Value result = function.temporary(Type.I1);
        emit(new Compare(result, predicate, left, right));
        return result;
    }

    private Value call(Signature callee, List<Value> arguments) {
        Value result = callee.returnType().equals(Type.VOID) ? null : function.temporary(callee.returnType());
        emit(new Call(result, callee, arguments));
        return result;
    }

    private Value promote(Value value) { return convert(value, Type.I32); }

    private Value convert(Value value, Type target) {
        if (value.type().equals(target)) return value;
        if (value.isConstant()) return Value.constant(target, Integer.parseInt(value.name()));
        Value result = function.temporary(target);
        emit(new Cast(result, target.equals(Type.I8) ? CastOp.TRUNC : CastOp.ZEXT, value));
        return result;
    }

    private static Value integer(int value) { return Value.constant(Type.I32, value); }
    private void emit(Instruction instruction) { current.add(instruction); }
    private void jump(BasicBlock target) { if (!current.terminated()) emit(new Jump(target)); }
}
