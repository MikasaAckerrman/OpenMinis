import com.openminis.app.nativecore.MinisCore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * [W3-D1] Drives the real libminiscore.so (host build, {@code --features jni})
 * through the real JNI symbol names — the boundary no {@code cargo test} and
 * no JVM unit test crosses.
 *
 * The vectors are read from SseNativeTest.kt: the single stored copy both
 * other gates are pinned to. So three independent proofs meet on one file:
 *   cargo test            — the hex IS what the scanner emits
 *   SseNativeTest (JVM)   — the hex decodes to exactly what org.json keeps
 *   this smoke            — the hex is what comes back OUT of the JNI boundary
 *
 * Usage: java -Djava.library.path=<dir with libminiscore.so> -cp <classes> JniSmoke <path to SseNativeTest.kt>
 * Exit code 1 on any failure.
 */
public final class JniSmoke {
    private JniSmoke() {}

    public static void main(String[] args) throws Exception {
        System.loadLibrary("miniscore");
        MinisCore core = new MinisCore();
        List<String> failures = new ArrayList<>();

        // 1. every stored vector, byte for byte, across the boundary
        List<String[]> vectors = new ArrayList<>();
        for (String line : Files.readAllLines(Paths.get(args[0]), StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (!t.startsWith("V(\"\"\"")) continue;
            int split = t.indexOf("\"\"\", \"", 5); // needle: closing quotes, comma, space, opening quote
            int end = t.lastIndexOf("\")");
            if (split < 0 || end < 0) {
                failures.add("unparsable vector line: " + t);
                continue;
            }
            vectors.add(new String[] {t.substring(5, split), t.substring(split + 6, end)});
        }
        if (vectors.size() < 12) failures.add("vector list shrank: " + vectors.size());
        for (String[] v : vectors) {
            byte[] record = core.nativeParseSse(v[0].getBytes(StandardCharsets.UTF_8));
            String actual = record == null ? null : hex(record);
            if (!v[1].equals(actual)) {
                failures.add("record drift for " + v[0] + "\n    expected " + v[1] + "\n    actual   " + actual);
            }
        }

        // 2. what must come back null: delegated / malformed / out of scope
        String[] nullPayloads = {
            "{}",                                   // nothing the loop reads
            "[]",                                   // not an object at all
            "[DONE]",
            "not json",
            "{\"choices\":[{\"delta\":{\"content\":\"a\",}}]}",        // trailing comma
            "{\"choices\":[{\"delta\":{\"content\":\"a\"}}]} x",       // trailing junk
            "{\"choices\":[{\"delta\":{\"content\":\"a\",\"content\":\"b\"}}]}", // duplicate key
            "{\"error\":{\"code\":1},\"choices\":[{\"delta\":{\"content\":\"a\"}}]}",
            "{\"type\":\"response.output_text.delta\",\"delta\":\"x\"}", // Responses API
            "{\"choices\":[{\"delta\":{\"role\":\"assistant\"}}],\"usage\":null}",
        };
        for (String p : nullPayloads) {
            byte[] record = core.nativeParseSse(p.getBytes(StandardCharsets.UTF_8));
            if (record != null) failures.add("expected null for <" + p + "> but got a " + record.length + "-byte record");
        }
        // invalid UTF-8 → null, never a crash
        if (core.nativeParseSse(new byte[] {'{', '"', 'x', '"', ':', '"', (byte) 0xFF, (byte) 0xFE, '"', '}'}) != null) {
            failures.add("invalid UTF-8 produced a record");
        }
        if (core.nativeParseSse(new byte[0]) != null) failures.add("empty input produced a record");

        // 3. a Rust panic is null, not a dead process — and the lib still works after
        byte[] panicked = core.nativePanicForTest();
        if (panicked != null) failures.add("nativePanicForTest did not panic");
        byte[] after = core.nativeParseSse(vectors.isEmpty() ? new byte[0]
                : vectors.get(0)[0].getBytes(StandardCharsets.UTF_8));
        if (after == null) failures.add("lib unusable after a caught panic");

        // 4. the second entry point, through the same wrapper
        byte[] empty = {0, 0, 0, 0};
        String body = new String(core.nativeRenderBody(empty, empty), StandardCharsets.UTF_8);
        if (!body.equals("{\"messages\":[]}")) failures.add("nativeRenderBody(empty, empty) → " + body);
        byte[] truncated = {4, 0, 0, 0};
        if (core.nativeRenderBody(truncated, empty) != null) failures.add("truncated header rendered");

        if (!failures.isEmpty()) {
            for (String f : failures) System.out.println("FAIL: " + f);
            System.out.println("JNI smoke: " + failures.size() + " FAILURE(S) over " + vectors.size() + " vectors");
            System.exit(1);
        }
        System.out.println("JNI smoke: " + vectors.size() + " vectors byte-exact across JNI, " + nullPayloads.length
                + " null-cases, panic → null (lib alive), nativeRenderBody OK");
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }
}
