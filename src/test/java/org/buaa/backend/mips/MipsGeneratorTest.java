package org.buaa.backend.mips;

import org.buaa.ir.Ir;
import org.buaa.ir.IrGeneratorTest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Runs real assembly with the optional external MARS jar; no third-party Java dependencies. */
public final class MipsGeneratorTest {
    private record Case(String name, String source, String input, String expected) { }

    public static void main(String[] args) throws Exception {
        List<Case> cases = new ArrayList<>();
        Path fixture = Path.of("src/test/resources/codegen");
        cases.add(new Case("classify", Files.readString(fixture.resolve("classify.sy")),
                Files.readString(fixture.resolve("classify.in")), Files.readString(fixture.resolve("classify.out"))));
        cases.add(new Case("recursive-calls", """
                int fact(int n){if(n<=1)return 1;return n*fact(n-1);}
                int fib(int n){if(n<2)return n;return fib(n-1)+fib(n-2);}
                int sum(int a,int b,int c,int d,int e,int f){return a+b+c+d+e+f;}
                int main(){printf("%d %d %d\\n",fact(6),fib(8),sum(1,fact(3),3,4,5,6));return 0;}
                """, "", "720 21 25\n"));
        cases.add(new Case("array-alias-static-shadow", """
                int global[4]={4};
                char text[4]="hi";
                int bump(int a[]){static int n=10; n=n+1; a[2]=n;return a[2];}
                void forward(int a[],char c[]){a[1]=8;c[0]='H';return;}
                int main(){int a[4]={1}; int x=bump(a);int y=bump(global);
                  forward(global,text);{int a=7; printf("%d ",a);}
                  printf("%d %d %d %d %d %s\\n",x,y,a[2],global[1],global[3],text);return 0;}
                """, "", "7 11 12 11 8 0 Hi\n"));
        cases.add(new Case("short-circuit", """
                int touched;
                int side(){touched=touched+1;return 1;}
                int main(){int z=0;
                  if(0 && side())z=1;
                  if(1 || side())z=z+2;
                  if(0 || side() && side())z=z+4;
                  if(!z || !side())z=99;
                  printf("%d %d\\n",z,touched);return 0;}
                """, "", "6 3\n"));
        cases.add(new Case("nested-switch-loop", """
                int main(){int i=0;int s=0;
                  while(i<5){i=i+1;
                    switch(i){case 1:s=s+10;case 2:s=s+20;break;case 3:continue;
                      default:s=s+1;}
                    s=s+100;if(i==4)break;}
                  switch('b'){case 'a':s=0;break;default:s=s+2;case 'c':s=s+3;}
                  switch(i){} switch(i){case 99:s=0;}
                  printf("%d %d\\n",i,s);return 0;}
                """, "", "4 356\n"));
        cases.add(new Case("unsigned-char", """
                char add(char a,char b){return a+b;}
                int main(){char a=(char)255;char b=(char)2;char c=add(a,b);char d=-b;
                  printf("%d %d %d %d %d %d\\n",(int)c,(int)d,(int)(a/b),(int)(a%b),(int)(a*b),(int)(b-a));
                  if(a>b && a!=(char)0)printf("high\\n");
                  if(!((char)0))printf("zero\\n");return 0;}
                """, "", "1 254 127 1 254 3\nhigh\nzero\n"));
        cases.add(new Case("signed-arithmetic", """
                int main(){int a=-17;int b=5;int max=2147483647;
                  printf("%d %d %d %d %d\\n",a/b,a%b,max+1,-(max+1),a*b);return 0;}
                """, "", "-3 -2 -2147483648 -2147483648 -85\n"));
        cases.add(new Case("large-frame-zero-fill", """
                int sum(int a[],int n){return a[0]+a[n-1];}
                int main(){int a[10000]={7};char text[20000]="ok";
                  a[9999]=9;printf("%d %d %d %s\\n",sum(a,10000),a[9998],(int)text[19999],text);return 0;}
                """, "", "16 0 0 ok\n"));
        cases.add(new Case("loop-initializers-and-arguments", """
                int n;
                int next(){n=n+1;return n;}
                int main(){int i=0;int s=0;
                  while(i<3){int a[3]={next(),next()};s=s+a[0]+a[1]+a[2];i=i+1;}
                  printf("%d %d %d\\n",s,next(),next());return 0;}
                """, "", "21 7 8\n"));
        cases.add(new Case("runtime-int-char", """
                int main(){int n=get_int();char c=get_char();put_int(n);put_char(c);put_char('\\n');return 0;}
                """, "-123\nZ\n", "-123Z\n"));
        cases.add(new Case("runtime-string-alias", """
                int main(){char s[8];get_string(s,8);put_str(s);put_string(s);return 0;}
                """, "abc\n", "abc\nabc\n"));

        String jar = args.length == 0 ? System.getenv("MARS_JAR") : args[0];
        Path directory = Files.createTempDirectory("sysy-mips-tests-");
        int executed = 0;
        for (Case test : cases) {
            Ir.Module module = IrGeneratorTest.compile(test.source());
            String assembly = new MipsGenerator().generate(module);
            require(assembly.contains(".globl main") && assembly.contains("__fn_main:"), "entry points");
            if (test.name().equals("classify")) require(assembly.contains("lbu ") && assembly.contains("sb "), "packed unsigned char arrays");
            Files.writeString(directory.resolve(test.name() + ".ll"), module.llvm());
            Path output = directory.resolve(test.name() + ".s");
            Files.writeString(output, assembly);
            if (jar != null && !jar.isBlank()) {
                execute(Path.of(jar).toAbsolutePath(), output, test, false);
                executed++;
                if (test.name().equals("classify") || test.name().equals("recursive-calls")) {
                    execute(Path.of(jar).toAbsolutePath(), output, test, true);
                    executed++;
                }
            }
        }
        System.out.println("Passed MIPS generation for " + cases.size() + " programs; MARS executions: " + executed + ".");
        System.out.println("Artifacts: " + directory);
        if (executed == 0) System.out.println("Set MARS_JAR or pass the jar path to enable execution tests.");
    }

    private static void execute(Path jar, Path assembly, Case test, boolean delayed) throws Exception {
        Path stdout = assembly.resolveSibling(test.name() + (delayed ? "-delayed" : "") + ".stdout");
        Path stderr = assembly.resolveSibling(test.name() + (delayed ? "-delayed" : "") + ".stderr");
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar.toString(), "--no-copyright", "--messages-to-stderr", "--assemble-error-exit-code=2",
                "--simulate-error-exit-code=3", "--max-steps=5000000"));
        if (delayed) command.add("--delayed-branching");
        command.add(assembly.toString());
        Process process = new ProcessBuilder(command).directory(assembly.getParent().toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try (var input = process.getOutputStream()) { input.write(test.input().getBytes(StandardCharsets.UTF_8)); }
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("MARS timed out: " + test.name());
        }
        String actual = Files.readString(stdout).replace("\r\n", "\n");
        String expected = test.expected().replace("\r\n", "\n");
        if (process.exitValue() != 0 || !expected.equals(actual)) {
            throw new AssertionError(test.name() + " (delayed=" + delayed + "), exit=" + process.exitValue()
                    + "\nExpected:\n" + expected + "\nActual:\n" + actual + "\nMARS:\n" + Files.readString(stderr));
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
