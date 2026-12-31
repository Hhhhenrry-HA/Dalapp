import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

// Reuse the Gradle signing properties of v37 without putting passwords in
// command arguments or checking out/building projects in the presence of the key.
class SignAndroid {
    private static String required(Properties props, String key) {
        String value = props.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(key);
        return value;
    }

    public static void main(String[] args) throws Exception {
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(System.getenv("SIGNING_CONFIG").getBytes(StandardCharsets.UTF_8)));
        Path store = Files.createTempFile(Path.of(System.getenv("RUNNER_TEMP")), "release-", ".key");
        try {
            Files.write(store, Base64.getMimeDecoder().decode(System.getenv("KEY_BASE64")));
            ProcessBuilder cmd = new ProcessBuilder(args[0], "sign", "--ks", store.toString(),
                "--ks-key-alias", required(props, "keyAlias"), "--ks-pass", "env:DALAPP_STORE",
                "--key-pass", "env:DALAPP_KEY", "--v4-signing-enabled", "false", "--out", args[2], args[1]);
            var env = cmd.environment();
            env.remove("KEY_BASE64");
            env.remove("SIGNING_CONFIG");
            env.put("DALAPP_STORE", required(props, "storePassword"));
            env.put("DALAPP_KEY", required(props, "keyPassword"));
            if (cmd.inheritIO().start().waitFor() != 0) throw new IOException("Signing failed");
        } finally {
            Files.deleteIfExists(store);
        }
    }
}
