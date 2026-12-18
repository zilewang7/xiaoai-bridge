package com.dsh.xaibridge;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

public final class RootUtil {

    public static final String TOKEN_PATH = "/data/user/0/com.miui.voiceassist/files/xaibridge_token.txt";

    private RootUtil() {}

    public static final class ExecResult {
        public final boolean ok;
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public ExecResult(boolean ok, int exitCode, String stdout, String stderr) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
        }
    }

    private static ExecResult runProcess(int timeoutSec, String... args) {
        Process process = null;
        try {
            process = new ProcessBuilder(args).start();
            StringBuilder out = new StringBuilder();
            StringBuilder err = new StringBuilder();
            final Process p = process;
            Thread tOut = new Thread(() -> readStream(p.getInputStream(), out));
            Thread tErr = new Thread(() -> readStream(p.getErrorStream(), err));
            tOut.start();
            tErr.start();
            boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new ExecResult(false, -1, out.toString().trim(), "Root 命令执行超时");
            }
            tOut.join(1000);
            tErr.join(1000);
            int code = process.exitValue();
            return new ExecResult(code == 0, code, out.toString().trim(), err.toString().trim());
        } catch (Exception e) {
            return new ExecResult(false, -1, "", e.getMessage() != null ? e.getMessage() : e.toString());
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }

    public static ExecResult runSu(String cmd, int timeoutSec) {
        // Use global mount namespace (-M / --mount-master) so cross-app /data/user/0/* paths
        // are visible despite Android AppData mount namespace isolation (APatch/FolkPatch/KSU/Magisk).
        ExecResult r = runProcess(timeoutSec, "su", "-M", "-c", cmd);
        if (r.ok) {
            return r;
        }
        ExecResult r2 = runProcess(timeoutSec, "su", "-mm", "-c", cmd);
        if (r2.ok) {
            return r2;
        }
        ExecResult r3 = runProcess(timeoutSec, "su", "-c", cmd);
        return r3.ok ? r3 : r;
    }

    public static ExecResult readBridgeToken() {
        return runSu("cat " + TOKEN_PATH, 6);
    }

    public static ExecResult restartXiaoAi() {
        return runSu("am force-stop com.miui.voiceassist", 8);
    }

    private static void readStream(java.io.InputStream is, StringBuilder sb) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        } catch (Exception ignored) {
        }
    }
}
