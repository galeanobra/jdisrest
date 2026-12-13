package es.unex.jdisrest.distributed;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A run that ends once the hypervolume of its front has not grown in {@value #WINDOW} evaluations
 * (the {@code stagnation.*} keys of its configuration, see {@link HypervolumeStagnation}), with
 * {@value EndOfRunScenario#BACKLOG} more results accepted while the algorithm thread was busy with
 * the one that met the criterion (see {@link EndOfRunScenario}). The box of the criterion lies
 * where no objective of ZDT1 reaches, so the hypervolume stays 0 and the run ends after exactly
 * {@value #WINDOW} of its {@value #BUDGET} evaluations: the status reports the results the
 * algorithm used, and everything that arrives afterwards is refused without being counted.
 */
@EnabledIfSystemProperty(named = "jdisrest.it", matches = "true",
        disabledReason = "an integration test: mvn verify runs it in a JVM of its own; -Djdisrest.it=true runs it alone")
class RunEndedOnStagnationIT extends EndOfRunScenario {

    private static final int BUDGET = 100;
    private static final int WINDOW = 3;

    @Override
    int budget() {
        return BUDGET;
    }

    @Override
    int used() {
        return WINDOW;
    }

    @Override
    String moreKeys() {
        return "stagnation.evaluations = " + WINDOW + "\nstagnation.idealPoint = -2, -2\n"
                + "stagnation.referencePoint = -1, -1\n";
    }

    @Override
    void endTheRun() {
        // Nothing to do: the algorithm thread has processed the result that meets the criterion,
        // and leaves its loop as soon as it is released.
    }

    @Test
    @Order(0)  // before the tests of EndOfRunScenario, the last of which shuts the master down
    void statusReportsTheResultsUsedAfterAnEndOnStagnation() throws Exception {
        JsonNode status = get("/api/v1/status");
        HypervolumeStagnation criterion = algorithm.getStagnation();

        assertAll(
                () -> assertTrue(status.get("finished").asBoolean(), "a run that stagnates is finished"),
                () -> assertEquals(WINDOW, status.get("evaluations").asInt(), "not the results still queued"),
                () -> assertEquals((double) WINDOW / BUDGET, status.get("progress").asDouble(), 1e-12,
                        "the budget was not spent"),
                () -> assertFalse(algorithm.isStopRequested(), "an end, not a stop"),
                () -> assertTrue(criterion.isStagnant()),
                () -> assertEquals(WINDOW, criterion.results(), "the queued results were never recorded"),
                () -> assertEquals("no growth of the hypervolume over 0.0 in 3 evaluations, in the box of ideal point "
                        + "[-2.0, -2.0], reference point [-1.0, -1.0]", criterion.describe(),
                        "the settings of the configuration"));
    }
}
