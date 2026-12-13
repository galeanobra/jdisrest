package es.unex.jdisrest.encodings;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import es.unex.jdisrest.config.AlgorithmConfig;
import es.unex.jdisrest.config.AlgorithmReconfiguration;
import es.unex.jdisrest.config.ConfigHistory;
import es.unex.jdisrest.config.ConfiguredMaster;
import es.unex.jdisrest.distributed.SteadyStateEvolutionaryAlgorithm;
import es.unex.jdisrest.distributed.algorithms.steadystate.HypervolumeSelection;
import es.unex.jdisrest.distributed.algorithms.steadystate.SMSEMOA;
import es.unex.jdisrest.distributed.rest.MasterFacade;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.uma.jmetal.problem.Problem;
import org.uma.jmetal.solution.compositesolution.CompositeSolution;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The run of {@link CompositeSmsemoaIT}, with an SMS-EMOA built by
 * {@code ConfiguredMaster.createAlgorithm} from a file ({@code encodings/smsemoa.properties}) that
 * gives the operators of each segment under its name and the box of the hypervolume contributions,
 * and with an {@link AlgorithmReconfiguration} registered as {@code ConfiguredMaster} registers
 * its own. Before the workers start, the test sends the configuration in use back with
 * {@code POST /api/v1/config}: once with points of three values for the two objectives, which gets
 * {@code 422} and changes nothing, and once with the budget raised from the 100 evaluations of the
 * file to 200 and the box moved, which applies, so the run ends on the new budget with the new box.
 */
@EnabledIfSystemProperty(named = "jdisrest.it", matches = "true",
        disabledReason = "an integration test: mvn verify runs it in a JVM of its own; -Djdisrest.it=true runs it alone")
class ConfiguredSmsemoaIT extends CompositeSmsemoaIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FILE = "smsemoa.properties";
    private static final String CONFIG = "/api/v1/config";

    private Problem<CompositeSolution> problem;
    private SteadyStateEvolutionaryAlgorithm<CompositeSolution> algorithm;
    private AlgorithmConfig config;
    private ConfigHistory history;

    // What the configuration endpoint answered, and the box in use, before the workers started.
    private HypervolumeSelection boxOfTheFile;
    private HttpResponse<String> threeValues;
    private HypervolumeSelection boxAfterTheRefusal;
    private HttpResponse<String> change;
    private String changed;
    private String inUse;

    @Override
    SteadyStateEvolutionaryAlgorithm<CompositeSolution> algorithm(String host, int port,
                                                                  Problem<CompositeSolution> problem, String tracesFolder) {
        try {
            Path file = Path.of(ConfiguredSmsemoaIT.class.getResource("/encodings/" + FILE).toURI());
            List<String> overrides = List.of("tracesFolder=" + tracesFolder);
            this.problem = problem;
            config = AlgorithmConfig.load(file, overrides, problem);
            algorithm = ConfiguredMaster.createAlgorithm(host, port, problem, config);
            history = ConfigHistory.of(file, overrides, config);
            return algorithm;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Records the start and registers the handler, as {@code ConfiguredMaster} does once the
     * budget is in {@code MasterFacade}, then edits the configuration in use and sends it back.
     */
    @Override
    void beforeTheWorkersStart(String url) throws Exception {
        history.recordStart(config);
        MasterFacade.setConfigurationHandler(new AlgorithmReconfiguration(algorithm, config, problem, history));
        boxOfTheFile = box();
        URI endpoint = URI.create(url + CONFIG);
        String current = send(HttpRequest.newBuilder(endpoint).GET()).body();
        assertTrue(current.contains("maxEvaluations = 100\n") && current.contains("idealPoint = 0, 0\n")
                && current.contains("referencePoint = 41, 41\n"), "GET serves the file with its override:\n" + current);

        threeValues = send(HttpRequest.newBuilder(endpoint).POST(HttpRequest.BodyPublishers.ofString(
                current.replace("idealPoint = 0, 0\n", "idealPoint = 0, 0, 0\n")
                        .replace("referencePoint = 41, 41\n", "referencePoint = 41, 41, 41\n"), StandardCharsets.UTF_8)));
        boxAfterTheRefusal = box();
        changed = current.replace("maxEvaluations = 100\n", "maxEvaluations = " + budget() + "\n")
                .replace("idealPoint = 0, 0\n", "idealPoint = -1, -1\n")
                .replace("referencePoint = 41, 41\n", "referencePoint = 50, 45.5\n");
        change = send(HttpRequest.newBuilder(endpoint).POST(HttpRequest.BodyPublishers.ofString(changed,
                StandardCharsets.UTF_8)));
        inUse = send(HttpRequest.newBuilder(endpoint).GET()).body();
    }

    /** The box the running algorithm measures the contributions in. */
    private HypervolumeSelection box() {
        return assertInstanceOf(SMSEMOA.class, algorithm).hypervolumeBox();
    }

    // ── Changes during the run ────────────────────────────────────────────────

    @Test
    void theAlgorithmStartsWithTheBoxOfTheFile() {
        assertEquals(new HypervolumeSelection(new double[] {0, 0}, new double[] {41, 41}), boxOfTheFile);
    }

    @Test
    void pointsWithAValueForEachOfThreeObjectivesAreRefusedWith422() throws IOException {
        JsonNode body = JSON.readTree(threeValues.body());

        assertAll(
                () -> assertEquals(422, threeValues.statusCode(), threeValues.body()),
                () -> assertEquals("idealPoint and referencePoint need one value per objective: the problem has 2 "
                        + "objectives, the points 3 values", body.get("error").asText()),
                () -> assertEquals(boxOfTheFile, boxAfterTheRefusal, "nothing changes"));
    }

    @Test
    void aNewBoxAppliesBeforeTheFirstResultAndStaysToTheEnd() throws IOException {
        JsonNode body = JSON.readTree(change.body());

        assertAll(
                () -> assertEquals(200, change.statusCode(), change.body()),
                () -> assertTrue(body.get("applied").asText().startsWith("SMS-EMOA, 200 evaluations, population 20, "
                        + "ideal point [-1, -1], reference point [50, 45.5], integer [crossover sbx (probability 0.9, "
                        + "distributionIndex 20), mutation polynomial (probability 0.3333, distributionIndex 20)], "
                        + "binary [crossover singlePoint (probability 0.9), mutation bitFlip (probability 0.1)], "),
                        "k/n over the 3 integers and the 10 bits: " + body),
                () -> assertEquals(changed, inUse, "GET serves the text applied"),
                () -> assertEquals(new HypervolumeSelection(new double[] {-1, -1}, new double[] {50, 45.5}), box(),
                        "the run ended with the new box"));
    }
}
