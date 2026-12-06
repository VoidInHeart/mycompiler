# mycompiler

评测入口为项目顶层、无 `package` 声明的 `Compiler.java`，其 `main` 方法调用
`src/main/java/org/buaa/Main.java` 中的 `org.buaa.Main.main(args)`。
编译器仅使用 JDK 标准库和项目自身的类，不依赖第三方包。

评测平台使用 Java 17；Gradle 工具链和 `--release` 均固定为 17。
现有代码中的 `record` 是 Java 17 支持的语言特性，不需要第三方包。

## 不使用 Gradle 编译运行

在项目根目录执行（先准备同目录下的 `testfile.txt`）：

```shell
javac --release 17 -encoding UTF-8 -d build/judge -sourcepath src/main/java Compiler.java
java -cp build/judge Compiler
```

本机 PowerShell 可显式使用 `D:/tool/java17`，避免 PATH 中的 Java 24：

```powershell
$javaSources = @(Get-ChildItem src/main/java -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
& 'D:/tool/java17/bin/javac.exe' --release 17 -encoding UTF-8 -d build/judge Compiler.java @javaSources
& 'D:/tool/java17/bin/java.exe' -cp build/judge Compiler
```

编译器依次运行词法、语法、语义分析、LLVM IR 生成、中间代码优化和 MIPS 生成。
正确程序默认只输出 `mips.txt`；有诊断错误时只输出 `error.txt`。
输出文件位于运行命令的当前目录，每次运行清理旧的目标文件和 `lexer.txt`、`parser.txt`、`symbol.txt`。

增加 `--emit-llvm` 可同时导出生成 MIPS 所用的 `llvm_ir.txt`。加上 `-O0` 可关闭优化，对照同一源程序生成的 IR 和汇编。

```powershell
& 'D:/tool/java17/bin/java.exe' -cp build/judge Compiler --emit-llvm
```

LLVM IR 使用独立的类型、指令、函数和基本块模型；MIPS 后端仅依赖 IR。
默认流水线在基本块内和跨基本块传播常量、折叠表达式、消除重复计算与死赋值，并对可识别的自然循环执行展开、外提和归纳变量优化。
支持函数调用与递归、数组与数组传参、静态局部变量、短路条件、循环、switch 贯穿以及字符转换。
MIPS 后端默认做函数内全局寄存器分配。形参、IR 临时值和地址未逃逸的局部标量可以跨基本块保存在寄存器中，寄存器不足时溢出到栈。`-O0` 同时关闭 IR 优化和寄存器分配。
设计和内部调用约定见 [docs/code-generation.md](docs/code-generation.md)。

## 使用 MARS 验证

[完整测试程序](src/test/resources/codegen/classify.sy) 已补齐对话样例缺失的花括号、`main()` 和字符引号，
对应的 [输入](src/test/resources/codegen/classify.in) 与 [期望输出](src/test/resources/codegen/classify.out) 一并保留。
把该程序复制为根目录 `testfile.txt` 后编译，再运行提供的 BUAA MARS：

```powershell
Copy-Item src/test/resources/codegen/classify.sy testfile.txt
& 'D:/tool/java17/bin/java.exe' -cp build/judge Compiler
$marsJar = 'C:/Users/RoyCai/Desktop/2026秋季/编译技术/实验/assembly_execution/mars-2026-BUAA.jar'
Get-Content -Raw src/test/resources/codegen/classify.in |
    & 'D:/tool/java17/bin/java.exe' -jar $marsJar --no-copyright --messages-to-stderr `
        --assemble-error-exit-code=2 --simulate-error-exit-code=3 mips.txt
```

MARS 自身日志走 stderr，源程序结果走 stdout；`score=29`，倒序为 `#7YX?2BB!9ZA`。
该版本 MARS 使用 `--help` 等长选项，不使用旧版的 `nc`、`sm` 参数。

## 语义分析、符号表与静态对象

`SemanticAnalyzer` 按源码顺序遍历 AST，使用栈式符号表解析标识符。
全局作用域编号为 1，每进入一个新作用域就递增，退出后不复用编号；
函数形参与函数体最外层局部声明共用作用域，嵌套 Block 创建新作用域。
空 Block 也消耗编号；switch 本身不是文法中的 Block，其 case 内显式 Block 才创建作用域。
函数先声明再检查函数体，支持直接递归；后面才声明的名字不可见。

独立调试时，`SemanticResult.symbolOutput()` 每行格式为 `作用域序号 名字 类型名称`，字段间一个空格。
按作用域编号升序输出，同一作用域按声明顺序输出，使用作业规定的 15 种类型名称。
`main` 是关键字，不进入符号表；main 的函数体仍建立作用域，并保留函数节点的符号绑定。

运行时函数 `get_int/get_char/get_string/put_int/put_char/put_str` 可直接调用，
并兼容配套库的 `put_string` 名称。`RuntimeLibrary` 提供独立签名表，
与普通函数一样检查实参数量、类型及返回类型，但不输出库符号，不消耗作用域编号或进入静态对象列表。
这些约定见 [grammar.md](grammar.md) 第 0 节；原始 PDF 复核结果见
[docs/semantic-audit.md](docs/semantic-audit.md)。

语义阶段检查 b–h、l–n，和词法 a、语法 i/j/k 共用 `DiagnosticEngine`。
名字重定义的函数体也会继续分析；三阶段错误汇总后按行号升序输出。
正式编译入口不再输出符号文件；每次运行清理旧的分析结果和代码生成结果。

语义阶段保存全局和静态局部对象的符号列表，保留类型、数组长度和初值，不分配槽位或计算偏移。
返回语句检查只记录当前函数的返回类型。局部对象由 IR 生成阶段转换为 `alloca`，
实际栈帧、对齐、参数区和临时值存储由 MIPS 后端统一计算，方便后续优化和目标扩展。

`new SemanticAnalyzer(diagnostics).analyze(ast)` 返回 `SemanticResult`，可以查询：

- `scopes()`：所有历史作用域及其中的符号。
- `symbolOf(node)`：声明、形参、函数、LVal 和函数调用绑定的符号。
- `expressionInfo(expr)`：表达式类型及可选编译期常量值。
- `staticObjects()`：按声明遍历顺序保存的全局对象和 static 局部对象符号，不包含布局信息。

常量折叠支持字符转义、显式转换、char 模 256 回绕和常量数组元素读取；
初值保留字符串截断、部分初始化补零、全局/静态对象默认零初始化的信息。
普通未初始化局部变量和运行时表达式的值保持未知。
详细设计及错误定位规则见 [docs/semantic-analysis.md](docs/semantic-analysis.md)。

## 语法分析与 AST

`Parser` 使用 Java 递归调用栈实现递归下降分析，覆盖 `grammar.md` 中的完整文法。
表达式按优先级分层，左递归部分用循环消除，AST 中保留左结合关系。
`Parser.output()` / `Parser.writeTo(path)` 仍可输出语法分析结果，用于单独调试语法阶段，
评测入口现在不输出 `parser.txt`。语法结果按源码顺序输出 `类别码 原文`，在每次文法归约后输出 `<非终结符>`；
按课程输出约定省略 `<Decl>`、`<BType>`、`<BlockItem>`，不输出 EOF。
例如 `1 + 2 + 3` 会在每次加法归约时输出 `<AddExp>`，而非只在表达式末尾输出一次。

词法和语法阶段共享 `DiagnosticEngine`：即使词法已报错也继续语法分析。
缺少 `;`、`)`、`]` 分别记录 i/j/k，行号取缺失位置之前最后一个实际 token 的行号，
按插入标点恢复，不消耗后续 token；错误按行号升序写入 `error.txt`。

`new Parser(tokens, diagnostics).parse()` 返回 `Ast.CompUnit`。
AST 区分声明、函数、语句、初值、表达式，包含原始 token 和从 1 开始、左闭右开的源码范围；
列表不可变，可选子节点为 `null`。正常分析及上述错误恢复均会生成完整 AST，供后续语义分析使用。
`Parser` 自身不检查语义错误，交由后续 `SemanticAnalyzer` 处理。
文法保证之外的结构性错误（如缺少左花括号）会抛出
带源码位置的异常，不编造未规定的错误类别。

回归测试仅依赖 JDK 17：

```powershell
$javaSources = @(Get-ChildItem src/main/java,src/test/java -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
& 'D:/tool/java17/bin/javac.exe' --release 17 -encoding UTF-8 -d build/semantic-tests Compiler.java @javaSources
$testClasspath = (Resolve-Path build/semantic-tests).Path
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.parser.ParserTest
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.semantic.SemanticModelTest
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.semantic.SemanticAnalyzerTest
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.ir.IrGeneratorTest
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.ir.ScalarOptimizerTest
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.ir.LoopOptimizerTest
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.ir.InductionOptimizerTest
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.CompilerTest
$env:MARS_JAR = 'C:/Users/RoyCai/Desktop/2026秋季/编译技术/实验/assembly_execution/mars-2026-BUAA.jar'
& 'D:/tool/java17/bin/java.exe' -cp $testClasspath org.buaa.backend.mips.MipsGeneratorTest
```

也可执行 `./gradlew.bat check` 运行上述九组测试。三个优化测试任务分别为 `scalarOptimizerTest`、`loopOptimizerTest` 和 `inductionOptimizerTest`。
`mipsTest` 检查两种模式生成的代码和优化后的 SSA 定义支配关系。设置 `MARS_JAR` 后，还会实际运行两套汇编并逐项对照期望输出。

## 提交目录

提交时必须同时包含 `Compiler.java`、`config.json` 和编译器源码。
提交包中不需要包含 `build/`、`.gradle/`、`.idea/` 或本地测试产物。
若平台递归编译全部 Java 源文件并用 `-d` 指定类文件输出目录，可以保留当前源码目录结构。
若平台只运行 `javac Compiler.java`，则需要将 `src/main/java/org` 复制到提交目录顶层，组成：

```text
提交目录/
├── Compiler.java
├── config.json
└── org/
    └── buaa/
        ├── Main.java
        ├── ast/
        ├── diagnostic/
        ├── lexer/
        ├── parser/
        ├── semantic/
        └── source/
```

此时可在提交目录执行 `javac -encoding UTF-8 Compiler.java` 和 `java Compiler`。
只提交顶层 `Compiler.java` 会缺少 `org.buaa` 类；这些是项目源码，不是第三方包。

本地也可以继续使用 Gradle；在 PowerShell 中设置 `$env:JAVA_HOME = 'D:/tool/java17'`
后执行 `./gradlew.bat classes`，会同时编译顶层入口和 `src/main/java` 中的类。
