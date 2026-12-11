package es.unex.jdisrest.distributed;

import es.unex.jdisrest.distributed.SteadyStateMasterTest.TestGenerationalMaster;
import es.unex.jdisrest.distributed.SteadyStateMasterTest.TestSteadyStateMaster;
import es.unex.jdisrest.distributed.rest.ConfigurationHandler;
import es.unex.jdisrest.distributed.rest.MasterFacade;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.solution.Solution;

import java.util.List;

import static es.unex.jdisrest.distributed.AbstractMasterTest.stderrOf;
import static es.unex.jdisrest.distributed.SteadyStateMasterTest.task;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The REST layer of a JVM serves one master at a time: another master cannot take it while the
 * first is active, takes it once the first has been shut down, and is then the one served,
 * whatever its kind, with a facade that has forgotten the earlier run. Tested on masters built
 * without their REST server, which take the REST layer as the server constructors do around the
 * start of their server ({@code OneMasterAtATimeIT} does it with real servers).
 */
class OneMasterAtATimeTest {

    @AfterEach
    void freeTheRestLayer() {
        AbstractMaster.freeRestLayer();
    }

    /** Takes the REST layer and registers the master, as its server constructor does. */
    static <M extends AbstractMaster<?, ?>> M serve(M master) {
        master.takeRestLayer();
        master.register();
        return master;
    }

    @Test
    void masterBuiltWithoutAServerDoesNotTakeTheRestLayer() {
        new TestSteadyStateMaster();
        new TestGenerationalMaster();

        assertNull(SteadyStateMaster.getInstance());
        assertNull(GenerationalMaster.getInstance());
        assertDoesNotThrow(() -> serve(new TestSteadyStateMaster()));
    }

    @Test
    void secondMasterWhileTheFirstIsActiveIsRefusedWithAClearMessage() {
        TestSteadyStateMaster first = serve(new TestSteadyStateMaster());
        TestGenerationalMaster second = new TestGenerationalMaster();

        IllegalStateException[] error = {null};
        String log = stderrOf(() -> error[0] = assertThrows(IllegalStateException.class, second::takeRestLayer));

        assertEquals("Another master is still active in this JVM: " + TestSteadyStateMaster.class.getName()
                + ". The REST layer serves one master at a time: call shutdown() on that master before creating"
                + " another, or run each master in a JVM of its own.", error[0].getMessage());
        assertTrue(log.contains(error[0].getMessage()), "and logged: " + log);
        assertSame(first, SteadyStateMaster.getInstance(), "the first master is still the one served");
        assertNull(GenerationalMaster.getInstance());
    }

    @Test
    void masterThatHasBeenShutDownGivesWayWithAWarning() {
        TestSteadyStateMaster first = serve(new TestSteadyStateMaster());
        stderrOf(first::shutdown);
        TestSteadyStateMaster second = new TestSteadyStateMaster();

        String log = stderrOf(second::takeRestLayer);

        assertTrue(log.contains("WARN") && log.contains("This JVM already ran a master ("
                + TestSteadyStateMaster.class.getName() + "), which has been shut down; this master takes its place"
                + " in the REST layer, with counters and status.json of its own"), log);
        assertNull(SteadyStateMaster.getInstance(), "nothing is served until the new master's constructor has finished");
        second.register();
        assertSame(second, SteadyStateMaster.getInstance());
    }

    @Test
    void generationalMasterAfterASteadyStateOneIsTheOneServed() throws InterruptedException {
        // The facade used to keep serving the steady-state master after its shutdown: the
        // workers of the generational master got 410, and its first generation never ended.
        TestSteadyStateMaster first = serve(new TestSteadyStateMaster());
        stderrOf(first::shutdown);
        assertTrue(MasterFacade.isFinished(), "a master that has been shut down sends the workers away");

        TestGenerationalMaster second = new TestGenerationalMaster();
        stderrOf(() -> serve(second));
        second.submitTasks(List.of(task(1), task(2)));

        assertNull(SteadyStateMaster.getInstance());
        assertSame(second, GenerationalMaster.getInstance());
        assertFalse(MasterFacade.isFinished(), "the workers of the generational master are not sent away");
        ParallelTask<Solution<?>> claimed = MasterFacade.claimNextTask("w1", 1);
        assertEquals(1L, claimed.getIdentifier(), "and they get its tasks");
    }

    @Test
    void theRestLayerForgetsTheRunOfAMasterThatHasBeenShutDown() throws InterruptedException {
        TestSteadyStateMaster first = serve(new TestSteadyStateMaster());
        MasterFacade.init(1000, 0);
        MasterFacade.setConfigurationHandler(new ConfigurationHandler() {
            @Override public String current() { return ""; }
            @Override public String apply(String properties) { return ""; }
        });
        first.submitTask(task(1));
        ParallelTask<Solution<?>> claimed = MasterFacade.claimNextTask("w1", 1);
        assertTrue(MasterFacade.submitResult(claimed.getIdentifier(), "w1"));
        stderrOf(first::shutdown);

        stderrOf(() -> serve(new TestSteadyStateMaster()));

        assertEquals(0, MasterFacade.getTotalEvaluations());
        assertEquals(0, MasterFacade.getTotalTasksDispatched());
        assertEquals(-1, MasterFacade.getMaxEvaluations());
        assertNull(MasterFacade.getStartTime());
        assertNull(MasterFacade.configurationHandler(), "/api/v1/config answers 501 until the new run registers one");
        String log = stderrOf(() -> MasterFacade.init(500, 0));
        assertFalse(log.contains("more than once"), "the new run is initialized afresh: " + log);
        assertEquals(500, MasterFacade.getMaxEvaluations());
        assertNotNull(MasterFacade.getStartTime());
    }
}
