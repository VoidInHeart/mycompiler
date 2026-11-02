# 代码生成

## LLVM IR

`new IrGenerator(semantic).generate(ast)` 把通过诊断检查的 AST 转为 `Ir.Module`。
模块包含运行时声明、全局对象、函数、基本块及带类型的指令；`module.llvm()` 输出 LLVM 文本。
MIPS 后端与优化阶段使用结构化 IR，无需再次遍历 AST 或解析 LLVM 文本。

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
