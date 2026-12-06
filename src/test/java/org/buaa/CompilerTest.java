package org.buaa;

import org.buaa.backend.mips.MipsGenerator;
import org.buaa.ir.IrGeneratorTest;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** 真正启动评测入口，验证文件协议和连续运行时的旧文件清理。 */
public final class CompilerTest {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("sysy-compiler-tests-");
        officialSamples(directory);
        for (String name : List.of("symbol.txt", "error.txt", "parser.txt", "lexer.txt", "mips.txt", "llvm_ir.txt")) {
            Files.writeString(directory.resolve(name), "stale");
        }
        Files.writeString(directory.resolve("testfile.txt"), """
                const int N=2;
                int f(int p){{char c;} int x; return p;}
                int main(){static char text[N]="ab"; return 0;}
                """);
        runCompiler(directory);
        assemblyPresent(directory);
        absent(directory, "error.txt", "parser.txt", "lexer.txt", "symbol.txt", "llvm_ir.txt");

        runCompiler(directory, "--emit-llvm");
        assemblyPresent(directory);
        if (!read(directory, "llvm_ir.txt").contains("define i32 @main()")) {
            throw new AssertionError("Explicit LLVM output missing main");
        }
        absent(directory, "error.txt", "parser.txt", "lexer.txt", "symbol.txt");

        String optionSource = "int main(){int k=3;int unused=get_int();if(k==3)k=k*14;return k;}";
        Files.writeString(directory.resolve("testfile.txt"), optionSource);
        runCompiler(directory, "--emit-llvm");
        String optimized = read(directory, "llvm_ir.txt");
        if (!optimized.contains("ret i32 42") || optimized.contains("mul i32") || !optimized.contains("call i32 @get_int")) {
            throw new AssertionError("Expected propagated constant result and preserved input call:\n" + optimized);
        }
        runCompiler(directory, "-O0", "--emit-llvm");
        if (!read(directory, "llvm_ir.txt").contains("mul i32") || !read(directory, "mips.txt").contains("mult ")) {
            throw new AssertionError("-O0 must bypass optimization for both emitters");
        }
        equal(new MipsGenerator(false).generate(IrGeneratorTest.compile(optionSource)), read(directory, "mips.txt"),
                "-O0 must select the stack-only MIPS backend");
        runCompiler(directory);
        absent(directory, "llvm_ir.txt");

        Files.writeString(directory.resolve("testfile.txt"), """
                const int c=1;
                int c;
                void v(){return 1;}
                int missing(){}
                int f(int x){return x;}
                int main(){
                    unknown=1;
                    f();
                    f('a');
                    c=2;
                    int x=1
                    int a[2;
                    if(x & 1);
                    f(1;
                    printf("%d");
                    break;
                    switch(x){case 1:;case 1:;}
                    return 0;
                }
                """);
        runCompiler(directory);
        equal("2 b\n3 f\n4 g\n7 c\n8 d\n9 e\n10 h\n11 i\n12 k\n13 a\n14 j\n15 l\n16 m\n17 n\n",
                read(directory, "error.txt"), "all error categories are sorted across all phases");
        absent(directory, "symbol.txt", "parser.txt", "lexer.txt", "llvm_ir.txt", "mips.txt");

        Files.writeString(directory.resolve("testfile.txt"), "int main(){return 0;}");
        runCompiler(directory);
        assemblyPresent(directory);
        absent(directory, "error.txt", "parser.txt", "lexer.txt", "llvm_ir.txt", "symbol.txt");
        System.out.println("Passed compiler entry-point checks (file protocol, official samples, optimized output and -O0).");
    }

    private static void officialSamples(Path directory) throws Exception {
        // PDF 第 14 页及测评机的错误样例：第 5 行的两条语句必须保留在同一行。
        Files.writeString(directory.resolve("testfile.txt"), """
                const int const1 = 1, const2 = -100;
                int change1;
                int gets1(int var1,int var2){
                    const1 = 999;
                    change1 = var1 + var2          return (change1);
                }
                int main(){
                    change1 = 10;
                    printf("Hello World");
                    return 0;
                }
                """);
        runCompiler(directory);
        equal("4 h\n5 i\n", read(directory, "error.txt"), "official error sample");
        absent(directory, "symbol.txt", "parser.txt", "lexer.txt", "llvm_ir.txt", "mips.txt");

        // 测评机正确样例：包含运行时调用、静态局部变量和嵌套作用域。
        Files.writeString(directory.resolve("testfile.txt"), """
                const int year = 2026, month = 9;
                int day;

                int getDay(){
                    static int day;
                    day = get_int();
                    return day;
                }

                int fun(){
                    return 12345;
                }

                int main(){
                    day = getDay();
                    printf("Tody is %d-%d-%d\\n", year, month, day);

                    {
                        int length = fun();
                        if(length > 4){
                            printf("%d\\n", length);
                        }
                    }

                    return 0;
                }
                """);
        runCompiler(directory);
        if (Files.exists(directory.resolve("error.txt"))) {
            throw new AssertionError("Official valid sample rejected:\n" + read(directory, "error.txt"));
        }
        assemblyPresent(directory);
        absent(directory, "error.txt", "parser.txt", "lexer.txt", "llvm_ir.txt", "symbol.txt");
    }

    private static void runCompiler(Path directory, String... options) throws Exception {
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(entry -> Path.of(entry).toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
        Path log = directory.resolve("process.log");
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, "Compiler"));
        command.addAll(List.of(options));
        Process process = new ProcessBuilder(command).directory(directory.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("Compiler did not terminate");
        }
        equal(0, process.exitValue(), "Compiler process: " + Files.readString(log));
    }

    private static String read(Path directory, String file) throws Exception {
        return Files.readString(directory.resolve(file)).replace("\r\n", "\n");
    }

    private static void assemblyPresent(Path directory) throws Exception {
        String assembly = read(directory, "mips.txt");
        if (!assembly.contains(".globl main") || !assembly.contains("__fn_main:")) {
            throw new AssertionError("Generated assembly is missing main");
        }
    }

    private static void absent(Path directory, String... names) {
        for (String name : names) {
            if (Files.exists(directory.resolve(name))) {
                throw new AssertionError("Unexpected output file: " + name);
            }
        }
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!expected.equals(actual)) {
            throw new AssertionError(message + "\nExpected: " + expected + "\nActual: " + actual);
        }
    }
}
