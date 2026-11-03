# 代码生成

## 编译入口和输出

`Compiler` 默认读取当前目录的 `testfile.txt`，通过 LLVM IR 和空优化流水线生成 `mips.txt`。
`Compiler --emit-llvm` 额外输出流水线之后的 `llvm_ir.txt`，方便检查后续优化效果。
不输出 lexer/parser/symbol 文件；有前端诊断时只写 `error.txt`。
每次运行在读源码前清理旧的分析结果、IR、MIPS 和诊断，避免无效输入留下旧目标代码。
结构性语法错误仍沿用 Parser 的带位置异常，不编造课程未规定的错误码。

## LLVM IR

`new IrGenerator(semantic).generate(ast)` 把通过诊断检查的 AST 转为 `Ir.Module`。
模块包含运行时声明、全局对象、函数、基本块及带类型的指令；`module.llvm()` 输出 LLVM 文本。
MIPS 后端与优化阶段使用结构化 IR，无需再次遍历 AST 或解析 LLVM 文本。

语义接口提供 `symbolOf`、`expressionInfo` 和 `staticObjects()`，后者只包含静态对象的符号。
语义阶段不再分配逻辑槽位或维护活动记录；IR 生成和 MIPS 布局各自负责对应阶段的对象表示。

IR 使用 `i32` 表示 int，`i8` 表示无符号 char，比较结果使用 `i1`，随后零扩展为语言规定的 int。
char 算术先零扩展到 `i32`，运算后截断到 `i8`；char 到 int 转换使用 `zext`。
数组对象为 `[N x T]`，数组形参为 `T*`；`getelementptr` 区分数组对象的 `0,index` 和指针形参的 `index`。

局部标量和数组使用入口块中的 `alloca`；声明的初始化仍发生在源码所在的控制流位置。
循环中的声明不会重复分配栈空间。部分初始化数组补零，大数组尾部用循环生成紧凑 IR。
全局变量、全局常量和静态局部变量进入模块全局存储，静态局部变量只初始化一次。
普通未初始化局部对象不额外初始化。

`if`、`while` 和 `switch` 降低为条件分支与跳转，保留 case 贯穿行为。
break 使用最近的循环或 switch 出口，continue 使用最近的循环条件块。
逻辑与、逻辑或生成短路控制流，只有需要时才执行右操作数。
所有基本块都以终结指令结束，return/break/continue 后的不可达语句不继续生成。

`printf` 先从左到右求值全部实参，再输出格式字符串与参数。
文字片段放入以零结尾的只读全局 char 数组，格式符转为 `put_int`、`put_char`、`put_string` 调用。
`put_str` 作为 `put_string` 的别名处理，模块声明用户给出的六种运行时函数。

## 优化扩展

`IrPipeline.unoptimized().run(module)` 目前使用空 pass 列表，不改变模块。
后续优化实现 `IrPass.run(Ir.Module)`，按顺序注册到 `new IrPipeline(List.of(...))`。
pass 可以修改基本块和指令列表，也可以返回替换模块；后端应使用流水线返回的模块。
当前基于内存的 IR 为后续常量传播、控制流简化、mem2reg 留出入口。
新增指令种类时，需要同时扩展 LLVM 打印器与目标后端。

`IrGeneratorTest` 检查 char 转换、运行时调用、数组/静态对象、短路调用所在基本块、
分支目标、终结指令、SSA 名称唯一性、调用/返回/访存类型以及长左结合表达式。

## MIPS 后端

`new MipsGenerator().generate(module)` 只依赖 IR。当前以正确性为先，使用固定栈帧和临时值溢出槽，
尚未实现寄存器分配或指令优化。每个函数的帧包含：调用其他函数所需的最大实参区、形参副本、
局部对象、IR 临时值和保存的 `$fp/$ra`。调用者把所有实参按顺序写入自己的实参区，
被调用者从入口时的 `$sp` 读取，返回值使用 `$v0`；支持任意数量的参数和递归调用。
这是编译器内部约定，不是面向外部目标文件链接的 o32 ABI。

局部 char 对象按字节存储，char 数组元素间隔 1 字节，int 数组元素间隔 4 字节；
char 读取用 `lbu`，写入用 `sb`。参数槽和临时值槽均为 4 字节。
加减使用不触发溢出异常的 `addu/subu`，乘除模使用 LO/HI，保留有符号 int 语义。
静态对象进入 `.data`，零初始化尾部用 `.space`，文字片段使用数值 `.byte` 避免汇编转义差异。
入口 `main` 调用生成的主函数，再通过 syscall 10 结束程序。

运行时函数映射到 MARS syscall：get_int=5、get_char=12、get_string=8、put_int=1、
put_char=11、put_string/put_str=4。get_string 沿用 MARS 服务 8 的长度及换行保留规则。
目标代码可直接运行，不需要另外链接库。跳转后显式生成 `nop`，兼容 MARS 开启或关闭延迟分支。
大栈偏移通过保留寄存器 `$t8` 展开，条件分支使用近距离标签和绝对跳转，避免分支距离限制。

`MipsGeneratorTest` 生成并检查多个程序；通过环境变量 `MARS_JAR` 或第一个命令行参数
指定外部 jar 后，会实际执行并逐字比较 stdout。测试保留 IR、汇编、stdout 和 stderr 到其报告的临时目录，
不把 MARS 的版本信息与日志混入源程序输出。
