import com.kotera.port.erbcc.compile.CompileFailure;
import com.kotera.port.erbcc.compile.CompileResult;
import com.kotera.port.erbcc.compile.CorpusCompile;
import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;

/**
 * K10 对拍用只读观测器：用现有 Kotlin 编译器类跑一次全量解析，导出完整
 * {@code file:line<TAB>message} 失败表。
 *
 * <p>它不是编译器的一部分，也不改变编译结果；只有当 parity 两条腿都失败、
 * 需要证明「同一错误集合」时才由 devtools/erbcc_rs_parity.py 编译并运行。
 * 用法：{@code DumpFailures <corpusRoot> <out.tsv>}。
 */
public final class DumpFailures {
    private DumpFailures() {}

    public static void main(String[] args) throws Exception {
        CompileResult result = CorpusCompile.INSTANCE.compile(
            Paths.get(args[0]), null, null, false,
            Collections.emptyList(), false, false, null, Collections.emptyMap());
        Path out = Paths.get(args[1]);
        try (BufferedWriter writer = Files.newBufferedWriter(out)) {
            for (CompileFailure failure : result.getFailures()) {
                writer.write(failure.getFile() + ":" + failure.getLine()
                    + "\t" + failure.getMessage() + "\n");
            }
        }
        System.out.println("failures=" + result.getFailures().size()
            + " ok=" + result.getOk());
    }
}
