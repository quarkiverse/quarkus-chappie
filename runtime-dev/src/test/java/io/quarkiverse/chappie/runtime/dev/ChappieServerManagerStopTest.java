package io.quarkiverse.chappie.runtime.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import io.quarkus.dev.console.DevConsoleManager;
import io.quarkus.devmcp.spi.McpServerConfiguration;

/**
 * Unit tests for the {@link ChappieServerManager} process lifecycle (see quarkus-chappie issue #209): stopping the
 * manager must terminate the chappie-server process it tracks, and starting it must reuse an already running server
 * whose configuration did not change.
 */
class ChappieServerManagerStopTest {

    private static String realUserHome;
    private static final AtomicReference<ProcessHandle> trackedProcess = new AtomicReference<>();
    private static final List<ProcessHandle> spawnedProcesses = new ArrayList<>();
    private final List<ChappieServerManager> managers = new ArrayList<>();

    @BeforeAll
    static void setUp() {
        realUserHome = System.getProperty("user.home");
        ChappieServerManager.registerProcessHandler(trackedProcess::get, trackedProcess::set);
        DevConsoleManager.register("chappie.setBaseUrl", (Function<Map<String, String>, Object>) params -> null);
    }

    @AfterEach
    void cleanup() {
        for (ChappieServerManager manager : managers) {
            shutdownLogStreamingQuietly(manager);
        }
        managers.clear();
        for (ProcessHandle process : spawnedProcesses) {
            process.destroyForcibly();
        }
        spawnedProcesses.clear();
        trackedProcess.set(null);
        System.clearProperty("quarkus.http.host");
        System.clearProperty("quarkus.http.port");
    }

    @Test
    void stopTerminatesTheTrackedServerProcess() throws Exception {
        ChappieServerManager manager = newManager(false);
        ProcessHandle handle = spawnDummyProcess("120");

        trackedProcess.set(handle);
        assertTrue(manager.isRunning(), "the manager should report the tracked process as running");

        manager.stop();

        assertTrue(!handle.isAlive(), "the chappie-server process must be terminated on stop");
        assertNull(ChappieServerManager.getProcess(), "the tracked process handle must be cleared on stop");
    }

    @Test
    void stopClearsTheHandleOfAnAlreadyDeadProcess() throws Exception {
        ChappieServerManager manager = newManager(false);
        ProcessHandle handle = spawnDummyProcess("0");
        handle.onExit().get(10, TimeUnit.SECONDS);

        trackedProcess.set(handle);
        manager.stop();

        assertNull(ChappieServerManager.getProcess(), "the handle of a dead process must be cleared on stop");
    }

    @Test
    void startReusesARunningServerWithSameConfiguration() throws Exception {
        int runningPort = findFreePort();
        System.setProperty("quarkus.http.host", "localhost");
        System.setProperty("quarkus.http.port", "8080");
        ChappieServerManager manager = newManager(true);
        ProcessHandle handle = spawnDummyProcess("120",
                "quarkus.http.host=localhost",
                "quarkus.http.port=" + runningPort,
                "chappie.log.request=true",
                "chappie.log.response=true",
                "chappie.openai.base-url=http://localhost:1234",
                "chappie.openai.api-key=test-key",
                "chappie.openai.model-name=m1",
                "chappie.mcp.servers=http://localhost:8080/q/dev");
        trackedProcess.set(handle);

        Map<String, String> result = callStart(manager);

        assertNotNull(result);
        assertSame(handle, ChappieServerManager.getProcess(),
                "a start() with an unchanged configuration must reuse the running chappie-server process");
        assertTrue(handle.isAlive(), "the running chappie-server process must not be restarted");
        assertEquals("http://localhost:" + runningPort, assistantBaseUrl(manager),
                "the assistant must keep pointing at the running chappie-server port");
    }

    /**
     * Builds a manager bound to a temporary "user home". The version directory contains a dummy chappie-server.jar so
     * that {@code isInstalled()} reports the server as installed.
     *
     * @param withConfiguration whether the assistant configuration file is written, i.e. whether {@code init(...)}
     *        would auto-start the server
     */
    private ChappieServerManager newManager(boolean withConfiguration) throws Exception {
        Path userHome = Files.createTempDirectory("chappie-test-home");
        Path configDir = userHome.resolve(".quarkus").resolve("chappie");
        Files.createDirectories(configDir);
        Path versionDir = configDir.resolve("9.9.9-test");
        Files.createDirectories(versionDir);
        Files.write(versionDir.resolve("chappie-server.jar"), new byte[] { 0x50, 0x4b, 0x03, 0x04 });

        System.setProperty("user.home", userHome.toString());
        ChappieServerManager manager;
        try {
            manager = new ChappieServerManager();
            managers.add(manager);
            setField(manager, "mcpServerConfiguration", new McpServerConfiguration(true));
            manager.init("9.9.9-test", "4.0.0", new ChappieAssistant(), null, "/q/dev");
        } finally {
            System.setProperty("user.home", realUserHome);
        }

        if (withConfiguration) {
            Properties properties = new Properties();
            properties.setProperty("name", "OpenAI");
            properties.setProperty("OpenAI.baseUrl", "http://localhost:1234");
            properties.setProperty("OpenAI.model", "m1");
            properties.setProperty("OpenAI.apiKey", "test-key");
            try (var out = Files.newOutputStream(configDir.resolve("chappie-assistant.properties"))) {
                properties.store(out, "test configuration");
            }
        }
        return manager;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> callStart(ChappieServerManager manager) throws Exception {
        Method method = ChappieServerManager.class.getDeclaredMethod("start");
        method.setAccessible(true);
        return (Map<String, String>) method.invoke(manager);
    }

    private static void setField(ChappieServerManager manager, String fieldName, Object value) throws Exception {
        Field field = ChappieServerManager.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(manager, value);
    }

    private static String assistantBaseUrl(ChappieServerManager manager) throws Exception {
        Field assistantField = ChappieServerManager.class.getDeclaredField("assistant");
        assistantField.setAccessible(true);
        ChappieAssistant assistant = (ChappieAssistant) assistantField.get(manager);
        Field baseUrlField = ChappieAssistant.class.getDeclaredField("baseUrl");
        baseUrlField.setAccessible(true);
        return (String) baseUrlField.get(assistant);
    }

    private static void shutdownLogStreamingQuietly(ChappieServerManager manager) {
        try {
            Field streamingField = ChappieServerManager.class.getDeclaredField("logStreaming");
            streamingField.setAccessible(true);
            streamingField.set(manager, false);
            Field executorField = ChappieServerManager.class.getDeclaredField("logExecutor");
            executorField.setAccessible(true);
            ScheduledExecutorService executor = (ScheduledExecutorService) executorField.get(manager);
            if (executor != null) {
                executor.shutdownNow();
            }
        } catch (Exception ignored) {
            // test cleanup only
        }
    }

    private ProcessHandle spawnDummyProcess(String sleepSeconds, String... systemProperties) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", javaExecutable()).toString());
        for (String systemProperty : systemProperties) {
            command.add("-D" + systemProperty);
        }
        command.add("-cp");
        command.add(Paths.get(SleepMain.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        command.add(SleepMain.class.getName());
        command.add(sleepSeconds);
        ProcessHandle handle = new ProcessBuilder(command).start().toHandle();
        spawnedProcesses.add(handle);
        return handle;
    }

    private static String javaExecutable() {
        String osName = System.getProperty("os.name");
        if (osName != null && osName.toLowerCase().contains("windows")) {
            return "java.exe";
        }
        return "java";
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * A long running main class used to simulate a chappie-server process.
     */
    public static class SleepMain {
        public static void main(String[] args) throws Exception {
            Thread.sleep(Long.parseLong(args[0]) * 1000L);
        }
    }
}
