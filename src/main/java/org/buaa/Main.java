package org.buaa;

import org.buaa.ast.Ast;
import org.buaa.backend.mips.MipsGenerator;
import org.buaa.diagnostic.DiagnosticEngine;
import org.buaa.ir.Ir;
import org.buaa.ir.IrGenerator;
import org.buaa.ir.IrPipeline;
import org.buaa.lexer.Lexer;
import org.buaa.parser.Parser;
import org.buaa.semantic.SemanticAnalyzer;
import org.buaa.semantic.SemanticResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class Main {

    private static final Path INPUT_FILE = Path.of("testfile.txt");
    private static final Path MIPS_OUTPUT = Path.of("mips.txt");
    private static final Path LLVM_OUTPUT = Path.of("llvm_ir.txt");
    private static final Path ERROR_OUTPUT = Path.of("error.txt");

    public static void main(String[] args) {
        boolean emitLlvm = false;
        boolean optimize = true;
        for (String argument : args) {
            if (argument.equals("--emit-llvm")) emitLlvm = true;
            else if (argument.equals("-O0")) optimize = false;
            else throw new IllegalArgumentException("Unknown compiler option: " + argument);
        }
        try {
            // 每次编译先清理旧结果，错误程序不能留下上一次的可执行目标。
            for (String output : new String[]{"lexer.txt", "parser.txt", "symbol.txt", "mips.txt", "llvm_ir.txt", "error.txt"}) {
                Files.deleteIfExists(Path.of(output));
            }
            String source = Files.readString(INPUT_FILE);
            DiagnosticEngine diagnostics = new DiagnosticEngine();
            Ast.CompUnit ast = new Parser(new Lexer(source, diagnostics).tokenize(), diagnostics).parse();
            SemanticResult semantic = new SemanticAnalyzer(diagnostics).analyze(ast);
            if (diagnostics.hasErrors()) {
                diagnostics.writeTo(ERROR_OUTPUT);
                return;
            }
            Ir.Module module = new IrGenerator(semantic).generate(ast);
            module = (optimize ? IrPipeline.optimized() : IrPipeline.unoptimized()).run(module);
            String assembly = new MipsGenerator(optimize).generate(module);
            if (emitLlvm) Files.writeString(LLVM_OUTPUT, module.llvm());
            Files.writeString(MIPS_OUTPUT, assembly);
        } catch (IOException e) {
            throw new RuntimeException("Failed to read or write compiler files", e);
        }
    }

}
