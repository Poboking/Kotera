// Kotlin/JVM reference for the current core-vm FormStringTerm path: Kotlin `Double.toString()` on the
// JVM is `java.lang.Double.toString(double)`. Inputs (name/bits) are read from the C# oracle TSV so
// both references cover exactly the same bit patterns; this file is documentation only -- the Rust
// target is the C# oracle (see double_fmt_vectors.tsv), and the Kotlin side is pending wiring.
//
// Usage: java JvmDoubleOracle.java <double_fmt_vectors.tsv> <kotlin_jvm_vectors.tsv>

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class JvmDoubleOracle {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("usage: JvmDoubleOracle <double_fmt_vectors.tsv> <out.tsv>");
            System.exit(2);
        }
        List<String> lines = Files.readAllLines(Path.of(args[0]), StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("# JVM Double.toString() reference vectors (current Kotlin/JVM FormStringTerm path)\n");
        sb.append("# generator: eratw-vm-exec/tests/oracle/jvm_ref/JvmDoubleOracle.java (single-file source launcher)\n");
        sb.append("# java.version: ").append(System.getProperty("java.version")).append('\n');
        sb.append("# columns: name<TAB>bits_hex<TAB>culture<TAB>utf16le_hex\n");
        int n = 0;
        for (String line : lines) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\\t", -1);
            if (f.length != 4 || !f[2].equals("inv")) {
                continue;
            }
            double value = Double.longBitsToDouble(Long.parseUnsignedLong(f[1], 16));
            byte[] bytes = Double.toString(value).getBytes(StandardCharsets.UTF_16LE);
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format("%02X", b & 0xFF));
            }
            sb.append(f[0]).append('\t').append(f[1]).append("\tjvm\t").append(hex).append('\n');
            n++;
        }
        Files.writeString(Path.of(args[1]), sb.toString(), StandardCharsets.UTF_8);
        System.out.println("wrote " + args[1] + ": rows=" + n + " java=" + System.getProperty("java.version"));
    }
}
