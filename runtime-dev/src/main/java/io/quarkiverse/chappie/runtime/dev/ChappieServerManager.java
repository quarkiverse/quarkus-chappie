package io.quarkiverse.chappie.runtime.dev;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;

import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import io.quarkus.assistant.runtime.dev.Assistant;
import io.quarkus.dev.console.DevConsoleManager;
import io.quarkus.devmcp.spi.McpEvent;
import io.quarkus.devmcp.spi.McpServerConfiguration;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.runtime.util.ClassPathUtils;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.subscription.Cancellable;

@ApplicationScoped
public class ChappieServerManager {
    private static final Logger LOG = Logger.getLogger(ChappieServerManager.class);
    private final SubmissionPublisher<String> logPublisher = new SubmissionPublisher<>();
    private ScheduledExecutorService logExecutor;
    private volatile boolean logStreaming = false;
    private Future<?> logTask;

    private ChappieAssistant assistant;
    private String version;
    private String quarkusVersion;
    private Map<String, String> chappieRAGProperties;

    private String devMcpPath;
    private boolean mcpEnabled = true; // default

    private static Supplier<ProcessHandle> getCurrentProcess;
    private static Consumer<ProcessHandle> setCurrentProcess;

    @Inject
    McpServerConfiguration mcpServerConfiguration;

    @Inject
    Multi<McpEvent> mcpEventStream;

    private Cancellable subscription;

    void start(@Observes StartupEvent ev) {
        subscription = mcpEventStream
                .onOverflow().buffer(256)
                .onFailure().invoke(t -> LOG.error("MCP Event stream failed upstream", t))
                .subscribe().with(
                        evt -> {
                            try {
                                handleMcpEvent(evt);
                            } catch (Throwable t) {
                                LOG.errorf(t, "MCP Handler failed for event: %s", evt);
                            }
                        },
                        t -> LOG.error("MCP Subscription terminated by upstream failure", t));
    }

    public static void registerProcessHandler(Supplier<ProcessHandle> getter, Consumer<ProcessHandle> setter) {
        getCurrentProcess = getter;
        setCurrentProcess = setter;
    }

    public static ProcessHandle getProcess() {
        return getCurrentProcess.get();
    }

    public static void setProcess(ProcessHandle process) {
        setCurrentProcess.accept(process);
    }

    public SubmissionPublisher<String> init(String version, String quarkusVersion, ChappieAssistant assistant,
            Map<String, String> chappieRAGProperties, String devMcpPath) {
        this.assistant = assistant;
        this.version = version;
        this.quarkusVersion = quarkusVersion;
        this.chappieRAGProperties = chappieRAGProperties;
        this.devMcpPath = devMcpPath;
        if (Files.notExists(configDir)) {
            try {
                Files.createDirectories(configDir);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }

        if (Files.notExists(logFile)) {
            try {
                Files.createFile(logFile);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }

        // Make sure chappie server is installed
        if (!isInstalled()) {
            install(version);
        }

        // Make sure we start the server if it's configured
        if (isConfigured()) {
            start();
        }
        return this.logPublisher;
    }

    @Produces
    public Optional<Assistant> getAssistantIfConfigured() {
        if (isConfigured()) {
            return Optional.of(this.assistant);
        } else {
            return Optional.empty();
        }
    }

    public ChappieAssistant getChappieAssistant() {
        return this.assistant;
    }

    private boolean isInstalled() {
        if (version.endsWith("SNAPSHOT"))
            return false; // Always re-install snapshot
        Path chappieBase = getChappieBaseDir(version);
        if (Files.exists(chappieBase)) {
            Path chappieServer = getChappieServer(chappieBase);
            return Files.exists(chappieServer);
        }
        return false;
    }

    private void install(String version) {
        try {
            ClassPathUtils.consumeAsStreams("/bin/" + CHAPPIE_SERVER, (InputStream t) -> {
                try {
                    Path chappieBase = getChappieBaseDir(version);

                    if (!Files.exists(chappieBase)) {
                        Files.createDirectories(chappieBase);
                    }
                    Path chappieServer = getChappieServer(chappieBase);
                    File extractedFile = chappieServer.toFile();

                    try (FileOutputStream outputStream = new FileOutputStream(extractedFile)) {
                        t.transferTo(outputStream);
                    }
                } catch (IOException ex) {
                    LOG.error("Error saving Quarkus Assistant Server", ex);
                }
            });
        } catch (IOException ioe) {
            LOG.error("Error saving Quarkus Assistant Server", ioe);
        }
    }

    private void handleMcpEvent(McpEvent evt) {
        start();
    }

    public boolean isConfigured() {
        Properties properties = this.loadConfiguration(null);
        return properties.containsKey(KEY_NAME);
    }

    public Properties loadConfiguration(String name) {
        Properties fullProps = new Properties();

        if (Files.exists(configFile)) {
            try (InputStream in = Files.newInputStream(configFile)) {
                fullProps.load(in);
            } catch (IOException ex) {
                ex.printStackTrace();
            }
        }

        if (name == null || name.isBlank()) {
            name = fullProps.getProperty("name");
        }

        if (name == null || name.isBlank()) {
            return new Properties(); // or throw if name is mandatory
        }

        Properties scopedProps = new Properties();
        scopedProps.setProperty("name", name);

        String prefix = name + ".";

        for (String key : fullProps.stringPropertyNames()) {
            if (key.startsWith(prefix)) {
                String trimmedKey = key.substring(prefix.length());
                scopedProps.setProperty(trimmedKey, fullProps.getProperty(key));
            }
        }

        return scopedProps;
    }

    public boolean storeConfiguration(Map<String, String> configuration) {
        Properties existingProps = readFullConfiguration();

        String name = configuration.get("name");

        if (name != null && !name.isBlank()) {
            // Add new configuration with prefix (except "name" itself)
            configuration.forEach((key, value) -> {
                if (!"name".equals(key)) {
                    existingProps.setProperty(name + "." + key, value);
                } else {
                    existingProps.setProperty("name", value);
                }
            });
        } else {
            // Remove 'name' key if name is null or blank
            existingProps.remove("name");
        }

        // Store configuration
        return saveFullConfiguration(existingProps, this::start);
    }

    public boolean clearConfiguration() {
        Properties existingProps = readFullConfiguration();
        existingProps.remove("name");
        return saveFullConfiguration(existingProps, this::stop);
    }

    private Properties readFullConfiguration() {
        Properties existingProps = new Properties();

        // Load existing configuration if present
        if (Files.exists(configFile)) {
            try (InputStream in = Files.newInputStream(configFile)) {
                existingProps.load(in);
            } catch (IOException ex) {
                ex.printStackTrace();
            }
        }
        return existingProps;
    }

    private boolean saveFullConfiguration(Properties p, Runnable postAction) {
        try (OutputStream out = Files.newOutputStream(configFile)) {
            p.store(out, "Chappie Configuration");
            postAction.run();
            return true;
        } catch (IOException ex) {
            ex.printStackTrace();
            return false;
        }
    }

    public String getConfiguredProviderName() {
        Properties properties = this.loadConfiguration(null);
        return properties.getProperty(KEY_NAME, null);
    }

    public boolean isRunning() {
        ProcessHandle process = getProcess();
        return process != null && process.isAlive();
    }

    private Map<String, String> start() {
        Map<String, String> chappieServerArguments = getChappieServerArguments();
        if (isRunning()) {
            Map<String, String> arguments = getCurrentProcessArguments();
            Map<String, String> comparableArguments = chappieServerArguments != null
                    ? new HashMap<>(chappieServerArguments)
                    : null;
            if (comparableArguments != null && arguments.containsKey(SERVER_PROPERTY_KEY_PORT)) {
                // The port of the running server is not part of its configuration, it was dynamically assigned at
                // start-up: compare the configuration against the running server's port
                comparableArguments.put(SERVER_PROPERTY_KEY_PORT, arguments.get(SERVER_PROPERTY_KEY_PORT));
            }
            if (containsSameKeyValue(arguments, comparableArguments)) {
                LOG.debug("Chappie Server is already running with the same configuration");
                String chappieServerBase = "http://" + comparableArguments.get(SERVER_PROPERTY_KEY_HOST) + ":"
                        + comparableArguments.get(SERVER_PROPERTY_KEY_PORT);

                setAssistantBaseUrl(chappieServerBase);
                if (!logStreaming) {
                    startStreamingLog();
                }
                return arguments;
            } else {
                LOG.debug("Chappie Server is already running with a different configuration, restarting...");
                stop();
                terminateProcess();
            }
        }

        try {
            Path chappieServer = getChappieServer(this.version);

            List<String> command = new ArrayList<>();
            command.add(getJavaExecutable());
            for (Map.Entry<String, String> es : chappieServerArguments.entrySet()) {
                command.add("-D" + es.getKey() + "=" + es.getValue());
            }

            command.add("-jar");
            command.add(chappieServer.toString());

            LOG.debug("Starting Chappie Server with command: " + maskSensitiveValues(command));
            ProcessBuilder processBuilder = new ProcessBuilder(command)
                    .redirectOutput(logFile.toFile())
                    .redirectErrorStream(true);

            ProcessHandle handle = processBuilder.start().toHandle();
            setProcess(handle);

            chappieServerArguments.put("processId", String.valueOf(handle.pid()));

            String chappieServerBase = "http://" + chappieServerArguments.get(SERVER_PROPERTY_KEY_HOST) + ":"
                    + chappieServerArguments.get(SERVER_PROPERTY_KEY_PORT);

            setAssistantBaseUrl(chappieServerBase);

            startStreamingLog();

            return chappieServerArguments;
        } catch (IOException ex) {
            throw new UncheckedIOException("Problem while starting Chappie server", ex);
        }
    }

    private static boolean containsSameKeyValue(Map<String, String> args, Map<String, String> otherArgs) {
        if (args == null || otherArgs == null) {
            return false;
        }
        if (args.size() != otherArgs.size()) {
            return false;
        }
        return args.entrySet().stream()
                .allMatch(e -> Objects.equals(otherArgs.get(e.getKey()), e.getValue()));
    }

    private Map<String, String> getCurrentProcessArguments() {
        if (isRunning()) {
            Optional<String[]> arguments = getProcess().info().arguments();
            if (arguments.isPresent()) {
                String[] args = arguments.get();
                Map<String, String> currentArgs = new HashMap<>();
                for (String a : args) {
                    if (a.startsWith("-D")) {
                        String[] keyValue = a.substring(2).split("=", 2);
                        if (keyValue.length == 2) {
                            currentArgs.put(keyValue[0], keyValue[1]);
                        }
                    }
                }
                return currentArgs;
            }
        }
        return Map.of();
    }

    public void stop() {
        if (isRunning()) {
            setAssistantBaseUrl(null);
            stopStreamingLog();
        }
    }

    private void terminateProcess() {
        ProcessHandle process = getProcess();
        if (process == null) {
            return;
        }
        try {
            if (process.isAlive()) {
                LOG.debug("Stopping the Chappie Server process");
                process.destroy();
                try {
                    process.onExit().get(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    LOG.debug("Chappie Server did not exit gracefully, forcing the termination");
                    process.destroyForcibly();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                } catch (ExecutionException e) {
                    LOG.debugf(e, "Error while waiting for the Chappie Server process to exit");
                }
            }
        } finally {
            setProcess(null);
        }
    }

    private void startStreamingLog() {
        logStreaming = true;
        this.logExecutor = Executors.newSingleThreadScheduledExecutor();
        logExecutor.scheduleWithFixedDelay(() -> {
            try (BufferedReader reader = new BufferedReader(new FileReader(logFile.toFile()))) {
                String line;
                while (logStreaming) {
                    if ((line = reader.readLine()) != null) {
                        logPublisher.submit(line);
                    }
                }
            } catch (Exception e) {
                logPublisher.closeExceptionally(e);
                if (logExecutor != null && !logExecutor.isShutdown()) {
                    logExecutor.shutdownNow();
                }
            } finally {
                //publisher.close();
            }
        }, 0, 200, TimeUnit.MILLISECONDS);
    }

    private void stopStreamingLog() {
        logStreaming = false;
        if (logTask != null) {
            logTask.cancel(true);
        }
        if (logExecutor != null && !logExecutor.isShutdown()) {
            logExecutor.shutdownNow();
        }
        //publisher.close();
    }

    @PreDestroy
    public void destroy() {
        try (logPublisher) {
            stop();
        }
    }

    private Path getChappieServer(String version) {
        return getChappieServer(getChappieBaseDir(version));
    }

    private Path getChappieServer(Path chappieBase) {
        if (Files.exists(chappieBase)) {
            return chappieBase.resolve(new File(CHAPPIE_SERVER).getName());
        }
        return null;
    }

    private Path getChappieBaseDir(String version) {
        return configDir.resolve(version);
    }

    private String getJavaExecutable() {
        String javaExecutableName = "java";
        String osName = System.getProperty("os.name");
        if (osName != null && osName.toLowerCase().contains("windows")) {
            javaExecutableName = "java.exe";
        }
        return Paths.get(System.getProperty("java.home"), "bin", javaExecutableName).toString();
    }

    private int findAvailablePort(int startPort) {
        int port = startPort;
        while (true) {
            try (ServerSocket serverSocket = new ServerSocket(port)) {
                return port;
            } catch (IOException e) {
                port++;
            }
        }
    }

    private Map<String, String> getChappieServerArguments() {
        Properties providerProperties = this.loadConfiguration(null);
        if (providerProperties.containsKey(KEY_NAME)) {
            String provider = providerProperties.getProperty(KEY_NAME);

            Map<String, String> properties = new HashMap<>();
            int port = findAvailablePort(4315);
            properties.put(SERVER_PROPERTY_KEY_HOST, "localhost");
            properties.put(SERVER_PROPERTY_KEY_PORT, String.valueOf(port));
            properties.put("chappie.log.request", "true");
            properties.put("chappie.log.response", "true");

            String temperature = providerProperties.getProperty("temperature");
            if (temperature != null && !temperature.isBlank()) {
                properties.put("chappie.temperature", temperature);
            }

            String timeout = providerProperties.getProperty("timeout");
            if (timeout != null && !timeout.isBlank()) {
                properties.put("chappie.timeout", timeout);
            }

            String ragEnabled = providerProperties.getProperty("ragEnabled");
            if (ragEnabled != null && !ragEnabled.isBlank() && ragEnabled.equalsIgnoreCase("false")) {
                properties.put("chappie.rag.enabled", "false");
            }

            String ragMaxResults = providerProperties.getProperty("ragMaxResults");
            if (ragMaxResults != null && !ragMaxResults.isBlank()) {
                properties.put("chappie.rag.results.max", ragMaxResults);
            }

            String ragMinScore = providerProperties.getProperty("ragMinScore");
            if (ragMinScore != null && !ragMinScore.isBlank()) {
                properties.put("chappie.rag.score.min", ragMinScore);
            }

            String storeMaxMessages = providerProperties.getProperty("storeMaxMessages");
            if (storeMaxMessages != null && !storeMaxMessages.isBlank()) {
                properties.put("chappie.store.messages.max", storeMaxMessages);
            }

            if (isOpenAiCompatible(provider)) {
                String baseUrl = providerProperties.getProperty("baseUrl");
                if (baseUrl != null && !baseUrl.isBlank()) {
                    properties.put("chappie.openai.base-url", baseUrl);
                }
                String apiKey = resolveApiKey(providerProperties);
                if (apiKey != null && !apiKey.isBlank()) {
                    properties.put("chappie.openai.api-key", apiKey);
                }
                String model = providerProperties.getProperty("model");
                if (model != null && !model.isBlank()) {
                    properties.put("chappie.openai.model-name", model);
                }
            } else if (isOllama(provider)) {
                String baseUrl = providerProperties.getProperty("baseUrl");
                if (baseUrl != null && !baseUrl.isBlank()) {
                    properties.put("chappie.ollama.base-url", baseUrl);
                }
                String model = providerProperties.getProperty("model");
                if (model != null && !model.isBlank()) {
                    properties.put("chappie.ollama.model-name", model);
                }
            } else if (isGemini(provider)) {
                String apiKey = resolveApiKey(providerProperties);
                if (apiKey != null && !apiKey.isBlank()) {
                    properties.put("chappie.gemini.api-key", apiKey);
                }
                String model = providerProperties.getProperty("model");
                if (model != null && !model.isBlank()) {
                    properties.put("chappie.gemini.model-name", model);
                }
            } else if (isAnthropic(provider)) {
                String apiKey = resolveApiKey(providerProperties);
                if (apiKey != null && !apiKey.isBlank()) {
                    properties.put("chappie.anthropic.api-key", apiKey);
                }
                String model = providerProperties.getProperty("model");
                if (model != null && !model.isBlank()) {
                    properties.put("chappie.anthropic.model-name", model);
                }
            } else if (isWatsonX(provider)) {
                String apiKey = resolveApiKey(providerProperties);
                if (apiKey != null && !apiKey.isBlank()) {
                    properties.put("chappie.watsonx.api-key", apiKey);
                }
                String baseUrl = providerProperties.getProperty("baseUrl");
                if (baseUrl != null && !baseUrl.isBlank()) {
                    properties.put("chappie.watsonx.base-url", baseUrl);
                }
                String cloudRegion = providerProperties.getProperty("cloudRegion");
                if (cloudRegion != null && !cloudRegion.isBlank()) {
                    properties.put("chappie.watsonx.cloud-region", cloudRegion);
                }
                String projectId = providerProperties.getProperty("projectId");
                if (projectId != null && !projectId.isBlank()) {
                    properties.put("chappie.watsonx.project-id", projectId);
                }
                String model = providerProperties.getProperty("model");
                if (model != null && !model.isBlank()) {
                    properties.put("chappie.watsonx.model-name", model);
                }
            }

            // RAG Settings
            if (this.chappieRAGProperties != null && !this.chappieRAGProperties.isEmpty()) {

                for (Map.Entry<String, String> entry : this.chappieRAGProperties.entrySet()) {
                    if (!entry.getKey().endsWith(".active")) {
                        properties.put(entry.getKey().replaceFirst(".chappie.", "."), entry.getValue());
                    }
                }
                properties.put("quarkus.datasource.active", "true");
                if (this.quarkusVersion != null) {
                    properties.put("chappie.rag.quarkus-version", this.quarkusVersion);
                }
                properties.put("chappie.rag.project-dir",
                        System.getProperty("user.dir"));
            }

            // MCP Settings
            String mcpEnabled = providerProperties.getProperty("mcpEnabled");
            if (mcpEnabled != null && !mcpEnabled.isBlank() && mcpEnabled.equalsIgnoreCase("false")) {
                this.mcpEnabled = false;
            } else {
                this.mcpEnabled = true;
            }

            if (this.mcpEnabled && mcpServerConfiguration.isEnabled()) {

                String mcpExtraServers = getDevMCPServerUrl();

                String mcpServers = providerProperties.getProperty("mcpExtraServers");
                if (mcpServers != null && !mcpServers.isBlank()) {
                    mcpExtraServers = mcpExtraServers + "," + mcpServers;
                }
                properties.put("chappie.mcp.servers", mcpExtraServers);
            }

            return properties;
        }
        return null;
    }

    public boolean isOpenAiCompatible(String name) {
        return name != null
                && (name.equals(OPEN_AI) || name.equals(PODMAN_AI) || name.equals(OPENSHIFT_AI) || name.equals(GENERIC_OPENAI));
    }

    public boolean isOllama(String name) {
        return name != null
                && (name.equals(OLLAMA));
    }

    public boolean isGemini(String name) {
        return name != null && name.equals(GEMINI);
    }

    public boolean isAnthropic(String name) {
        return name != null && name.equals(ANTHROPIC);
    }

    public boolean isWatsonX(String name) {
        return name != null && name.equals(WATSONX);
    }

    public boolean isMcpEnabled() {
        return this.mcpEnabled;
    }

    private void setAssistantBaseUrl(String baseUrl) {
        this.assistant.setBaseUrl(baseUrl);

        Map<String, String> m = new HashMap<>();
        if (baseUrl != null) {
            m.put("baseUrl", baseUrl);
        }
        try {
            DevConsoleManager.invoke("chappie.setBaseUrl", m);
        } catch (RuntimeException e) {
            // Best effort: the Dev UI may not have registered the action (e.g. while shutting down)
            LOG.debugf(e, "Could not notify the Dev UI of the Chappie Server base URL change");
        }
    }

    private String getDevMCPServerUrl() {
        Config c = ConfigProvider.getConfig();
        String host = c.getValue("quarkus.http.host", String.class);
        int port = c.getValue("quarkus.http.port", Integer.class);
        return "http://" + host + ":" + port + this.devMcpPath;
    }

    /**
     * Resolves the API key from either a direct value or an environment variable.
     * If apiKeyFromEnv is "true", reads the value from the environment variable specified in apiKeyEnvVar.
     * Otherwise, returns the direct apiKey value.
     */
    private String resolveApiKey(Properties providerProperties) {
        String apiKeyFromEnv = providerProperties.getProperty("apiKeyFromEnv");
        if ("true".equalsIgnoreCase(apiKeyFromEnv)) {
            String envVarName = providerProperties.getProperty("apiKeyEnvVar");
            if (envVarName != null && !envVarName.isBlank()) {
                String envValue = System.getenv(envVarName);
                if (envValue == null || envValue.isBlank()) {
                    LOG.warnf("Environment variable '%s' is not set or is empty", envVarName);
                    return null;
                }
                LOG.debugf("Using API key from environment variable: %s", envVarName);
                return envValue;
            }
            return null;
        }
        return providerProperties.getProperty("apiKey");
    }

    /**
     * Masks sensitive values (API keys, passwords, secrets) in command arguments for safe logging.
     */
    private String maskSensitiveValues(List<String> command) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < command.size(); i++) {
            if (i > 0) {
                sb.append(" ");
            }
            String arg = command.get(i);
            if (arg.startsWith("-D") && containsSensitiveKey(arg)) {
                // Mask the value part after the '='
                int eqIndex = arg.indexOf('=');
                if (eqIndex > 0) {
                    sb.append(arg.substring(0, eqIndex + 1)).append("****");
                } else {
                    sb.append(arg);
                }
            } else {
                sb.append(arg);
            }
        }
        return sb.toString();
    }

    private boolean containsSensitiveKey(String arg) {
        String lowerArg = arg.toLowerCase();
        return lowerArg.contains("api-key") ||
                lowerArg.contains("apikey") ||
                lowerArg.contains("password") ||
                lowerArg.contains("secret") ||
                lowerArg.contains("token") ||
                lowerArg.contains("credential");
    }

    private final Path configDir = Paths.get(System.getProperty("user.home"), ".quarkus", "chappie");
    private final Path configFile = configDir.resolve("chappie-assistant.properties");
    private final Path logFile = configDir.resolve("chappie-assistant.log");

    private static final String CHAPPIE_SERVER = "chappie-server.jar";

    public static final String KEY_NAME = "name";

    public static final String OPEN_AI = "OpenAI";
    public static final String PODMAN_AI = "Podman AI";
    public static final String OPENSHIFT_AI = "OpenShift AI";
    public static final String GENERIC_OPENAI = "Generic OpenAI-Compatible";
    public static final String OLLAMA = "Ollama";
    public static final String GEMINI = "Gemini";
    public static final String ANTHROPIC = "Anthropic";
    public static final String WATSONX = "WatsonX";

    private static final String SERVER_PROPERTY_KEY_HOST = "quarkus.http.host";
    private static final String SERVER_PROPERTY_KEY_PORT = "quarkus.http.port";
    private static final long STOP_TIMEOUT_SECONDS = 5;

}
