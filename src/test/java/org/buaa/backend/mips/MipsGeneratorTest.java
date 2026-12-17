package org.buaa.backend.mips;

import org.buaa.ir.Ir;
import org.buaa.ir.IrGeneratorTest;
import org.buaa.ir.IrPipeline;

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

        cases.add(new Case("loop-boundaries", """
                int weighted(int n,int x){int sum=0;int i=0;
                  while(i<n){sum=sum+i*3+(x*x+1);i=i+1;}return sum;}
                int dozen(int x){int i=0;while(i<12){x=x+3*i;i=i+1;}return x+i;}
                int main(){int x=get_int();int a=0;int i=0;
                  while(i<3){a=a*10+i;i=i+1;}
                  int j=2147483646;int b=0;
                  while(j<2147483647){b=b+j*2;j=j+1;}
                  printf("%d %d %d %d %d %d\\n",weighted(0,x),weighted(4,x),a,b,j,dozen(x));return 0;}
                """, "2\n", "0 38 12 -4 2147483647 212\n"));
        cases.add(new Case("guarded-division-alias", """
                int touch(int a[],int b[]){int x=a[0];b[0]=x+1;return a[0]+x;}
                int main(){int n=get_int();int q=0;int i=0;int a[1]={4};
                  while(i<n){q=q+12/n;i=i+1;}
                  printf("%d %d\\n",q,touch(a,a));return 0;}
                """, "0\n", "0 9\n"));
        cases.add(new Case("signed-powers-of-two", """
                void show(int x){printf("%d %d %d %d\\n",x/8,x%8,x/65536,x%65536);return;}
                int main(){int x=get_int();show(x);show(-x);show(-2147483647-1);return 0;}
                """, "65539\n", "8192 3 1 3\n-8192 -3 -1 -3\n-268435456 0 -32768 0\n"));
        cases.add(new Case("register-loop", """
                int walk(int n,int step){char c=(char)250;int i=0;int sum=0;
                  while(i<n){if(i%2==0)c=c+(char)step;else c=c+(char)1;
                    sum=sum+(int)c;i=i+1;}return sum;}
                int main(){int n=get_int();printf("%d %d\\n",walk(n,3),walk(0,7));return 0;}
                """, "7\n", "530 0\n"));
        // The 17 integer arguments remain live across a recursive call that uses the same registers.
        // Reversing them at each call makes overlapping lifetimes and lost callee saves observable.
        cases.add(new Case("register-pressure", """
                int recur(int depth,int a,int b,int c,int d,int e,int f,int g,int h,int i,int j,
                          int k,int l,int m,int n,int o,int p,int q,int unused){
                  int child=0;
                  if(depth>0)child=recur(depth-1,q,p,o,n,m,l,k,j,i,h,g,f,e,d,c,b,a,1234);
                  return child+a+2*b+3*c+4*d+5*e+6*f+7*g+8*h+9*i+10*j+11*k+12*l
                       +13*m+14*n+15*o+16*p+17*q;}
                int main(){int x=get_int();
                  put_int(recur(2,x,x+1,x+2,x+3,x+4,x+5,x+6,x+7,x+8,x+9,x+10,x+11,
                                x+12,x+13,x+14,x+15,x+16,999));return 0;}
                """, "1\n", "4539"));

        cases.add(new Case("guarded-invariant-calls", """
                int g;
                int quotient(int n){return 45/n;}
                int read(int n){return n+g;}
                int sum(int n){int i=0;int s=0;while(i<n){s=s+quotient(n);i=i+1;}return s;}
                int main(){int n=get_int();int i=0;int s=0;
                  while(i<n){s=s+read(7);g=g+1;i=i+1;}
                  printf("%d %d %d\\n",sum(0),sum(n),s);return 0;}
                """, "3\n", "0 45 24\n"));
        cases.add(new Case("counted-fast-forward", """
                int up(int begin,int end){int i=begin;int j=5;
                  while(i<end){i=i+1;j=j+3;}return j;}
                int down(int begin,int end){int i=begin;int j=8;
                  while(i>end){i=i-1;j=j-7;}return j;}
                int main(){int k=3;int x=7;while(k<102){k=k+5;x=x+2;}
                  printf("%d %d %d %d %d %d\\n",up(3,0),up(-3,2),down(7,3),down(2,4),k,x);return 0;}
                """, "", "5 20 -20 8 103 47\n"));
        cases.add(new Case("affine-sums", """
                int up(int i,int n,int x){int s=7;int t=3;
                  while(i<n){s=s+i*3+x;t=t-x;i=i+1;}return s+t+i;}
                int down(int i,int n){int s=11;while(i>n){i=i-1;s=s-i*5;}return s+i;}
                int nested(int a[],int n){int i=0;int s=0;
                  while(i<n){int j=0;int x=a[i];while(j<n){s=s+x;j=j+1;}i=i+1;}return s;}
                int main(){int a[3]={3,7,-2};
                  printf("%d %d %d %d %d %d\\n",up(8,4,3),up(-2,5,9),down(5,-1),
                    down(0,1),nested(a,3),up(2147483644,2147483647,1));return 0;}
                """, "", "18 36 -35 11 24 -18\n"));
        cases.add(new Case("loop-test-effects", """
                int main(){int s=0;while(get_int()){s=s+get_int();}printf("%d %d\\n",s,get_int());return 0;}
                """, "1\n7\n1\n5\n0\n81\n", "12 81\n"));
        cases.add(new Case("inclusive-and-moving-bounds", """
                int sum(int i,int n){int s=0;while(i<=n){s=s+i;i=i+1;}return s;}
                int step(int i,int n){int s=0;while(n>=i){s=s+i;i=i+3;}return s+i;}
                int meet(int i,int j){while(i<j){i=i+1;j=j-1;}return i*100+j;}
                int main(){printf("%d %d %d %d %d\\n",sum(-2,4),sum(7,2),step(1,8),
                  meet(0,11),meet(7,7));return 0;}
                """, "", "7 0 22 605 707\n"));
        cases.add(new Case("runtime-stride", """
                int divide(int a,int d){int q=0;while(a>=d){a=a-d;q=q+1;}return q*100+a;}
                int up(int i,int n,int d){while(i<=n){i=i+d;}return i;}
                int until(int i,int n){int s=0;while(i!=n){s=s+1;i=i+1;}return s;}
                int main(){printf("%d %d %d %d %d %d\\n",divide(23,5),divide(0,5),up(2,0,0),
                  up(-2147483647-1,0,-1),up(-5,7,3),until(2147483646,-2147483647));return 0;}
                """, "", "403 0 2 2147483647 10 3\n"));
        cases.add(new Case("register-snapshots", """
                int inc(int x){return x+1;}
                int main(){int s=get_int();int t=0;int i=0;
                  while(i<6){int old=s;s=s+1;t=t+old;i=i+1;}
                  int before=s;s=s+3;int next=inc(s);
                  printf("%d %d %d %d\\n",t,before,s,next);return 0;}
                """, "2\n", "27 8 11 12\n"));
        cases.add(dynamicGroups());
        cases.add(new Case("single-recursive-expansion", """
                int fold(int x,int n){if(n==0)return x;if(n==1)return x+1;
                  int child=fold(x+1,n/2);
                  if(n%2==0)return child*2;return child-x;}
                int main(){int n=get_int();printf("%d %d %d %d\\n",
                  fold(3,0),fold(3,1),fold(3,n),fold(3,n+1));return 0;}
                """, "8\n", "3 4 56 25\n"));
        cases.add(constantDivisors());
        cases.add(new Case("signed-residue-tests", """
                void show(int x){int a=0;int b=0;int c=0;int d=0;int e=0;
                  if(x%2==1)a=1;if(-1==x%2)b=1;if(x%4==0)c=1;if(x%8!=-3)d=1;if(x%4==4)e=1;
                  printf("%d %d %d %d %d\\n",a,b,c,d,e);return;}
                int main(){int x=get_int();show(x);show(-x);show(0);show(-2147483647-1);return 0;}
                """, "11\n", "1 0 0 1 0\n0 1 0 0 0\n0 0 1 1 0\n0 0 1 1 0\n"));

        String jar = args.length == 0 ? System.getenv("MARS_JAR") : args[0];
        Path directory = Files.createTempDirectory("sysy-mips-tests-");
        int executed = 0;
        for (Case test : cases) {
            Ir.Module module = IrGeneratorTest.compile(test.source());
            for (boolean optimized : List.of(false, true)) {
                if (optimized) {
                    module = IrPipeline.optimized().run(module);
                    IrGeneratorTest.verifyOptimized(module);
                }
                MipsGenerator backend = optimized ? new MipsGenerator() : new MipsGenerator(false);
                String assembly = backend.generate(module);
                if (optimized && test.name().equals("constant-divisors")) {
                    require(!assembly.contains("  div "), "invariant divisors should use the high product");
                }
                require(assembly.contains(".globl main") && assembly.contains("__fn_main:"), "entry points");
                if (test.name().equals("classify")) require(assembly.contains("lbu ") && assembly.contains("sb "), "packed unsigned char arrays");
                String base = test.name() + (optimized ? "-opt" : "-O0");
                Files.writeString(directory.resolve(base + ".ll"), module.llvm());
                Path output = directory.resolve(base + ".s");
                Files.writeString(output, assembly);
                if (optimized && test.name().equals("register-loop")) {
                    String stackOnly = new MipsGenerator(false).generate(module);
                    long before = wordMemoryOperations(functionBody(stackOnly, "walk"));
                    long after = wordMemoryOperations(functionBody(assembly, "walk"));
                    require(after < before, "register allocation should reduce loop word loads/stores: "
                            + before + " -> " + after);
                    Path stackOutput = directory.resolve("register-loop-same-ir-stack.s");
                    Files.writeString(stackOutput, stackOnly);
                    if (jar != null && !jar.isBlank()) {
                        execute(Path.of(jar).toAbsolutePath(), stackOutput, test, false);
                        executed++;
                    }
                }
                if (jar != null && !jar.isBlank()) {
                    execute(Path.of(jar).toAbsolutePath(), output, test, false);
                    executed++;
                    if (test.name().equals("classify") || test.name().equals("recursive-calls")
                            || test.name().equals("dynamic-groups")) {
                        execute(Path.of(jar).toAbsolutePath(), output, test, true);
                        executed++;
                    }
                }
            }
        }
        System.out.println("Passed MIPS generation for " + cases.size() + " programs; MARS executions: " + executed + ".");
        System.out.println("Artifacts: " + directory);
        if (executed == 0) System.out.println("Set MARS_JAR or pass the jar path to enable execution tests.");
    }

    private static Case dynamicGroups() {
        StringBuilder source = new StringBuilder("""
                int run(int n){int i=0;int s=1;int t=0;
                  while(i<n){s=s*2+i;t=t+s;i=i+1;}
                  while(i>0){s=s+i*i;i=i-1;}return s+t;}
                int inclusive(int n){int i=0;int j=n;int s=1;
                  while(i<=n){s=s*2+i;i=i+1;}
                  while(j>=0){s=s+j*j;j=j-1;}return s;}
                int main(){
                """);
        StringBuilder expected = new StringBuilder();
        for (int n : new int[]{-1, 0, 1, 3, 4, 7, 8, 9, 15, 16, 17, 35}) {
            source.append("printf(\"%d %d\\n\",run(").append(n).append("),inclusive(").append(n).append("));");
            int s = 1, t = 0;
            for (int i = 0; i < n; i++) {
                s = s * 2 + i;
                t += s;
            }
            for (int i = n; i > 0; i--) s += i * i;
            int sum = 1;
            for (int i = 0; i <= n; i++) sum = sum * 2 + i;
            for (int j = n; j >= 0; j--) sum += j * j;
            expected.append(s + t).append(' ').append(sum).append('\n');
        }
        return new Case("dynamic-groups", source.append("return 0;}").toString(), "", expected.toString());
    }

    private static Case constantDivisors() {
        int[] divisors = {3, -5, 7, 10, -31, 65537, 998244353, -1000000007, Integer.MAX_VALUE};
        StringBuilder program = new StringBuilder("void show(int x){");
        for (int d : divisors) {
            program.append("printf(\"%d %d\\n\",x/(").append(d).append("),x%(").append(d).append("));");
        }
        program.append("return;} int main(){");
        StringBuilder input = new StringBuilder(), expected = new StringBuilder();
        for (int x : new int[]{Integer.MIN_VALUE, -1996488706, -998244354, -65537, -21, -1, 0,
                1, 14, 65536, 998244353, 1996488707, Integer.MAX_VALUE}) {
            program.append("show(get_int());");
            input.append(x).append('\n');
            for (int d : divisors) expected.append(x / d).append(' ').append(x % d).append('\n');
        }
        return new Case("constant-divisors", program.append("return 0;}").toString(),
                input.toString(), expected.toString());
    }

    /** Exclude parameter setup and callee saves so that only the emitted basic blocks are compared. */
    private static String functionBody(String assembly, String function) {
        int start = assembly.indexOf("__bb_" + function + "_");
        int end = assembly.indexOf("__return_" + function + ":", start);
        require(start >= 0 && end > start, "function body missing: " + function);
        return assembly.substring(start, end);
    }

    private static long wordMemoryOperations(String assembly) {
        return assembly.lines().map(String::stripLeading)
                .filter(line -> line.startsWith("lw ") || line.startsWith("sw ")).count();
    }

    private static void execute(Path jar, Path assembly, Case test, boolean delayed) throws Exception {
        String base = assembly.getFileName() + (delayed ? "-delayed" : "");
        Path stdout = assembly.resolveSibling(base + ".stdout");
        Path stderr = assembly.resolveSibling(base + ".stderr");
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
