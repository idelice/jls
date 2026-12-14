package org.javacs;

import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.javacs.lsp.*;

public class Main {
    private static final Logger LOG = Logger.getLogger("main");

    public static void setRootFormat() {
        var root = Logger.getLogger("");

        for (var h : root.getHandlers()) {
            h.setFormatter(new LogFormat());
        }
    }

    public static void main(String[] args) {
        boolean quiet = Arrays.asList(args).contains("--quiet");

        if (quiet) {
            LOG.setLevel(Level.OFF);
        }

        try {
            // JDK FINE logging for ProcessBuilder.start() is noisy and redundant with our own probe logs.
            Logger.getLogger("java.lang.ProcessBuilder").setLevel(Level.INFO);
            // Logger.getLogger("").addHandler(new FileHandler("javacs.%u.log", false));
            setRootFormat();

            // Kill build-tool subprocesses (and anything they started) however the JVM exits.
            Runtime.getRuntime().addShutdownHook(new Thread(
                    () -> ProcessHandle.current().descendants().forEach(ProcessHandle::destroyForcibly),
                    "jls-shutdown-cleanup"));

            LOG.info(
                    String.format(
                            "Starting JLS java.version=%s java.runtime.version=%s java.home=%s",
                            System.getProperty("java.version"),
                            System.getProperty("java.runtime.version"),
                            System.getProperty("java.home")));

            LSP.connect(JavaLanguageServer::new, System.in, System.out);
            // A lingering non-daemon thread must not keep the JVM and its heap alive after the client left.
            System.exit(0);
        } catch (Throwable t) {
            LOG.log(Level.SEVERE, t.getMessage(), t);

            System.exit(1);
        }
    }
}
