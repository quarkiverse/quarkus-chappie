package io.quarkiverse.chappie.runtime.dev;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.quarkus.dev.console.DevConsoleManager;
import io.quarkus.devmcp.spi.McpServerConfiguration;

/**
 * Unit tests for the {@link ChappieServerManager} process lifecycle (see quarkus-chappie issue #209):
 * {@code @PreDestroy destroy()} must leave the server process alive so live reloads can reuse it when the
 * configuration is unchanged, {@code start()} must terminate the running process when the configuration changes,
 * and {@link ChappieHotReplacementSetup#close()} must handle a null process handle cleanly.
 */
class ChappieServerManagerStopTest {

    private static String realUserHome;
    private static final AtomicReference<ProcessHandle> trackedProcess = new AtomicReference<>();
    private static final List<ProcessHandle> spawnedProcesses = new ArrayList<>();
    private final List<ChappieServerManager> managers = new ArrayList<>();

    @BeforeAll
    static void setUpClass() {
        realUserHome = System.getProperty("user.home");
        DevConsoleManager.register("chappie.setBaseUrl", (Function<Map<String, String>, Object>) params -> null);
    }

    @BeforeEach
    void setUp() {
        trackedProcess.set(null);
        ChappieServerManager.registerProcessHandler(trackedProcess::get, trackedProcess::set);
    }

    @AfterEach
    void cleanup() {
        for (ChappieServerManager manager : managers) {
            shutdownLogStreamingQuietly(manager);
        }
        managers.clear();
        ProcessHandle current = ChappieServerManager.getProcess();
        if (current != null && current.isAlive()) {
            current.destroyForcibly();
        }
        for (ProcessHandle process : spawnedProcesses) {
            process.destroyForcibly();
        }
        spawnedProcesses.clear();
        trackedProcess.set(null);
        System.clearProperty("quarkus.http.host");
        System.clearProperty("quarkus.http.port");
    }

    @Test
    void destroyLeavesServerRunningAndStartReusesItWithSameConfiguration() throws Exception {
        int runningPort = findFreePort();
        System.setProperty("quarkus.http.host", "localhost");
        System.setProperty("quarkus.http.port", "8080");
        ChappieServerManager managerBeforeReload = newManager("m1");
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

        managerBeforeReload.destroy();

        assertTrue(handle.isAlive(), "@PreDestroy destroy() must leave the chappie-server process running across live reloads");
        assertSame(handle, ChappieServerManager.getProcess(),
                "@PreDestroy destroy() must keep the tracked process handle intact");
        assertNull(assistantBaseUrl(managerBeforeReload),
                "@PreDestroy destroy() must still clear the assistant base URL");

        ChappieServerManager managerAfterReload = newManager("m1");
        Map<String, String> result = callStart(managerAfterReload);

        assertNotNull(result);
        assertSame(handle, ChappieServerManager.getProcess(),
                "start() after destroy() with unchanged configuration must reuse the running process");
        assertTrue(handle.isAlive(), "the reused chappie-server process must remain alive");
        assertEquals("http://localhost:" + runningPort, assistantBaseUrl(managerAfterReload),
                "the reloaded assistant must point at the reused chappie-server port");
    }

    @Test
    void destroyThenReuseStartRestartsLogStreaming() throws Exception {
        int runningPort = findFreePort();
        System.setProperty("quarkus.http.host", "localhost");
        System.setProperty("quarkus.http.port", "8080");
        ChappieServerManager managerBeforeReload = newManager("m1");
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

        managerBeforeReload.destroy();

        ChappieServerManager managerAfterReload = newManager("m1");
        SubmissionPublisher<String> logPublisher = logPublisher(managerAfterReload);
        List<String> receivedLines = new CopyOnWriteArrayList<>();
        logPublisher.subscribe(new Flow.Subscriber<String>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {
                receivedLines.add(item);
            }

            @Override
            public void onError(Throwable throwable) {
            }

            @Override
            public void onComplete() {
            }
        });

        callStart(managerAfterReload);

        assertSame(handle, ChappieServerManager.getProcess(),
                "start() after destroy() with unchanged configuration must reuse the running process");
        assertTrue(handle.isAlive(), "the reused chappie-server process must remain alive");

        Path reusedLogFile = logFile(managerAfterReload);
        Files.writeString(reusedLogFile, "chappie-server log line after live reload\n");

        awaitLogLine(receivedLines, "chappie-server log line after live reload");

        assertTrue(receivedLines.contains("chappie-server log line after live reload"),
                "the reuse branch of start() must restart log streaming so the reloaded manager's publisher receives lines");
    }

    @Test
    void startTerminatesRunningServerWhenConfigurationChanges() throws Exception {
        int runningPort = findFreePort();
        System.setProperty("quarkus.http.host", "localhost");
        System.setProperty("quarkus.http.port", "8080");
        ChappieServerManager manager = newManager("m2");
        ProcessHandle oldHandle = spawnDummyProcess("120",
                "quarkus.http.host=localhost",
                "quarkus.http.port=" + runningPort,
                "chappie.log.request=true",
                "chappie.log.response=true",
                "chappie.openai.base-url=http://localhost:1234",
                "chappie.openai.api-key=test-key",
                "chappie.openai.model-name=m1",
                "chappie.mcp.servers=http://localhost:8080/q/dev");
        trackedProcess.set(oldHandle);

        callStart(manager);

        assertFalse(oldHandle.isAlive(),
                "start() must terminate the running chappie-server process when the configuration changes");
        ProcessHandle newHandle = ChappieServerManager.getProcess();
        assertNotNull(newHandle, "start() must track the newly started chappie-server process");
        assertNotEquals(oldHandle.pid(), newHandle.pid(),
                "start() must replace the old process handle with a new process");
    }

    @Test
    void startReusesARunningServerWithSameConfiguration() throws Exception {
        int runningPort = findFreePort();
        System.setProperty("quarkus.http.host", "localhost");
        System.setProperty("quarkus.http.port", "8080");
        ChappieServerManager manager = newManager("m1");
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

    @Test
    void hotReplacementSetupCloseHandlesNullProcess() {
        ChappieHotReplacementSetup setup = new ChappieHotReplacementSetup();
        setup.setupHotDeployment(null);

        assertDoesNotThrow(setup::close,
                "ChappieHotReplacementSetup.close() must not throw when no process handle is set");
    }

    @Test
    void hotReplacementSetupCloseDestroysTrackedProcess() throws Exception {
        ChappieHotReplacementSetup setup = new ChappieHotReplacementSetup();
        setup.setupHotDeployment(null);
        ProcessHandle handle = spawnDummyProcess("120");
        ChappieServerManager.setProcess(handle);

        setup.close();
        handle.onExit().get(5, TimeUnit.SECONDS);

        assertFalse(handle.isAlive(),
                "ChappieHotReplacementSetup.close() must terminate the tracked chappie-server process on dev-mode exit");
    }

    /**
     * Builds a manager bound to a temporary "user home". The version directory contains a dummy chappie-server.jar so
     * that {@code isInstalled()} reports the server as installed.
     *
     * @param model the OpenAI model name to write to the configuration file, or {@code null} to leave unconfigured
     */
    private ChappieServerManager newManager(String model) throws Exception {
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

        if (model != null) {
            Properties properties = new Properties();
            properties.setProperty("name", "OpenAI");
            properties.setProperty("OpenAI.baseUrl", "http://localhost:1234");
            properties.setProperty("OpenAI.model", model);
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

    @SuppressWarnings("unchecked")
    private static SubmissionPublisher<String> logPublisher(ChappieServerManager manager) throws Exception {
        Field publisherField = ChappieServerManager.class.getDeclaredField("logPublisher");
        publisherField.setAccessible(true);
        return (SubmissionPublisher<String>) publisherField.get(manager);
    }

    private static Path logFile(ChappieServerManager manager) throws Exception {
        Field logFileField = ChappieServerManager.class.getDeclaredField("logFile");
        logFileField.setAccessible(true);
        return (Path) logFileField.get(manager);
    }

    private static void awaitLogLine(List<String> receivedLines, String expectedLine) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
        while (System.currentTimeMillis() < deadline) {
            if (receivedLines.contains(expectedLine)) {
                return;
            }
            Thread.sleep(100);
        }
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
        if (handle.info().arguments().isPresent()) {
            return handle;
        }
        // On Windows, OpenJDK's ProcessHandle.Info.arguments() always returns Optional.empty().
        // Keep delegating every lifecycle operation to the real OS process while exposing the spawned arguments.
        String[] spawnedArgs = command.subList(1, command.size()).toArray(String[]::new);
        ProcessHandle.Info realInfo = handle.info();
        ProcessHandle.Info infoWithArgs = (ProcessHandle.Info) Proxy.newProxyInstance(
                ProcessHandle.Info.class.getClassLoader(),
                new Class<?>[] { ProcessHandle.Info.class },
                (proxy, method, args) -> "arguments".equals(method.getName())
                        ? Optional.of(spawnedArgs)
                        : method.invoke(realInfo, args));
        return (ProcessHandle) Proxy.newProxyInstance(
                ProcessHandle.class.getClassLoader(),
                new Class<?>[] { ProcessHandle.class },
                (proxy, method, args) -> "info".equals(method.getName())
                        ? infoWithArgs
                        : method.invoke(handle, args));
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
