package es.unex.jdisrest.distributed;

import com.fasterxml.jackson.databind.ObjectMapper;
import es.unex.jdisrest.distributed.rest.MasterFacade;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.solution.integersolution.IntegerSolution;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static es.unex.jdisrest.distributed.SteadyStateMasterTest.task;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Masters with their REST server, several in one JVM, one at a time: a master whose server cannot
 * start leaves nothing behind, a second master is refused while the first is active, before it
 * starts a server, and takes the first one's place once it has been shut down, even if it is of
 * another kind. Each test shuts down the masters it started, so the next one can start its own.
 */
@EnabledIfSystemProperty(named = "jdisrest.it", matches = "true",
        disabledReason = "an integration test: mvn verify runs it in a JVM of its own; -Djdisrest.it=true runs it alone")
class OneMasterAtATimeIT {

    private static final String HOST = "127.0.0.1";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A steady-state master that hands out nothing, built with its REST server. */
    static final class SteadyState extends SteadyStateMaster<ParallelTask<IntegerSolution>, Void> {
        SteadyState(int port) {
            super(HOST, port, null);
        }

        @Override public boolean stoppingConditionIsNotMet() { return true; }
        @Override public ParallelTask<IntegerSolution> createNewTask() { return null; }
        @Override public List<ParallelTask<IntegerSolution>> createInitialTasks() { return List.of(); }
        @Override public void processComputedTask(ParallelTask<IntegerSolution> task) { }
        @Override public void initProgress() { }
        @Override public void updateProgress() { }
        @Override public Void getResult() { return null; }
    }

    /** A generational master of two tasks per generation, built with its REST server. */
    static final class Generational extends GenerationalMaster<ParallelTask<IntegerSolution>, Void> {
        Generational(int port) {
            super(HOST, port, null, 2);
        }

        @Override public boolean stoppingConditionIsNotMet() { return true; }
        @Override public List<ParallelTask<IntegerSolution>> createInitialTasks() { return List.of(); }
        @Override public void evolution(List<ParallelTask<IntegerSolution>> population) { }
        @Override public Void getResult() { return null; }
    }

    @TempDir
    Path dataPath;

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final List<AbstractMaster<?, ?>> started = new ArrayList<>();

    @BeforeEach
    void writeToATemporaryFolderAndListenOnlyHere() {
        System.setProperty("jdisrest.dataPath", dataPath.toString());
        System.setProperty("server.address", HOST);  // only this machine can reach the masters
    }

    @AfterEach
    void shutDownTheMastersStarted() {
        started.forEach(AbstractMaster::shutdown);
        http.close();
    }

    private <M extends AbstractMaster<?, ?>> M started(M master) {
        started.add(master);
        return master;
    }

    /** The URL in the {@code .master-endpoint} file, which the master started last wrote. */
    private String url() throws IOException {
        return JSON.readTree(Files.readString(dataPath.resolve(AbstractMaster.ENDPOINT_FILE_NAME))).get("url").asText();
    }

    private HttpResponse<String> get(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(HOST, 0));
            return socket.getLocalPort();
        }
    }

    @Test
    void masterWhoseServerCannotStartThrowsWritesNoEndpointFileAndLeavesTheRestLayerFree() throws IOException {
        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress(HOST, 0));
            int port = taken.getLocalPort();

            IllegalStateException error = assertThrows(IllegalStateException.class, () -> started(new SteadyState(port)));

            assertTrue(error.getMessage().startsWith("Could not start the REST server on port " + port + " — "),
                    error.getMessage());
            assertFalse(Files.exists(dataPath.resolve(AbstractMaster.ENDPOINT_FILE_NAME)),
                    "no endpoint for a server that is not there: it would send the workers to whatever holds the port");
        }
        SteadyState next = assertDoesNotThrow(() -> started(new SteadyState(0)), "the REST layer was given up");
        assertSame(next, SteadyStateMaster.getInstance());
    }

    @Test
    void secondMasterWhileTheFirstIsActiveIsRefusedBeforeItStartsAServer() throws Exception {
        SteadyState first = started(new SteadyState(0));
        String firstUrl = url();
        int port = freePort();

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> started(new Generational(port)));

        assertTrue(error.getMessage().startsWith("Another master is still active in this JVM: "
                + SteadyState.class.getName() + " serving " + firstUrl + ". "), error.getMessage());
        try (ServerSocket probe = new ServerSocket()) {
            assertDoesNotThrow(() -> probe.bind(new InetSocketAddress(HOST, port)), "no server was started on its port");
        }
        assertEquals(firstUrl, url(), "the endpoint file still names the first master");
        assertSame(first, SteadyStateMaster.getInstance());
        assertEquals(200, get(firstUrl + "/api/v1/status").statusCode(), "the first master still serves");
    }

    @Test
    void generationalMasterAfterASteadyStateOneThatHasBeenShutDownServesItsWorkers() throws Exception {
        SteadyState first = started(new SteadyState(0));
        MasterFacade.init(100, 0);
        first.shutdown();

        Generational second = started(new Generational(0));
        MasterFacade.init(50, 0);
        second.submitTasks(List.of(task(1), task(2)));
        HttpResponse<String> answer = get(url() + "/api/v1/tasks/next?workerId=w1");

        assertEquals(200, answer.statusCode(),
                "before 1.3.1 the steady-state master, stopped by its shutdown, answered 410 for it: " + answer.body());
        assertEquals(1, JSON.readTree(answer.body()).get("taskId").asLong());
        assertEquals(50, MasterFacade.getMaxEvaluations(), "the new run's budget, not the first one's");
        assertEquals(1, MasterFacade.getTotalTasksDispatched(), "the counters start again with the new run");
    }
}
