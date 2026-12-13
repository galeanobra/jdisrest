package es.unex.jdisrest.distributed;

import org.junit.jupiter.api.Test;
import org.uma.jmetal.component.catalogue.common.termination.impl.TerminationByEvaluations;
import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.problem.Problem;
import org.uma.jmetal.solution.integersolution.IntegerSolution;
import org.uma.jmetal.solution.integersolution.impl.DefaultIntegerSolution;
import org.uma.jmetal.util.bounds.Bounds;
import org.uma.jmetal.util.comparator.dominanceComparator.impl.DominanceWithConstraintsComparator;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static es.unex.jdisrest.distributed.SteadyStateEvolutionaryAlgorithmTest.awaitEnd;
import static es.unex.jdisrest.distributed.SteadyStateEvolutionaryAlgorithmTest.start;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The stagnation of the hypervolume ({@link HypervolumeStagnation}): the front of the results and
 * its hypervolume, when the count of results without an improvement starts again, what new
 * settings do, and how a steady-state run ends once the criterion is met, tested on algorithms
 * built without their REST server.
 */
class HypervolumeStagnationTest {

    private static final double DELTA = 1e-12;

    /** Longest wait for the algorithm thread; a test that reaches it fails. */
    private static final long TIMEOUT_S = 10;

    // ── Fixtures ──────────────────────────────────────────────────────────────

    /** A problem of two integer variables, {@code objectives} objectives and one constraint. */
    record Objectives(int objectives) implements Problem<IntegerSolution> {
        @Override public int numberOfVariables() { return 2; }
        @Override public int numberOfObjectives() { return objectives; }
        @Override public int numberOfConstraints() { return 1; }
        @Override public String name() { return "Objectives"; }
        @Override public IntegerSolution evaluate(IntegerSolution solution) { return solution; }

        @Override
        public IntegerSolution createSolution() {
            return new DefaultIntegerSolution(List.of(Bounds.create(0, 9), Bounds.create(0, 9)), objectives, 1);
        }
    }

    /** A solution with this constraint value and these objectives. */
    static IntegerSolution evaluated(double constraint, double... objectives) {
        IntegerSolution solution = new Objectives(objectives.length).createSolution();
        System.arraycopy(objectives, 0, solution.objectives(), 0, objectives.length);
        solution.constraints()[0] = constraint;
        return solution;
    }

    /** A feasible solution with these objectives. */
    static IntegerSolution result(double... objectives) {
        return evaluated(0.0, objectives);
    }

    /** A criterion in the box from (0, 0) to (1, 1), which normalization leaves as it is. */
    static HypervolumeStagnation unitBox(int evaluations, double minImprovement) {
        return new HypervolumeStagnation(evaluations, new double[] {0, 0}, new double[] {1, 1}, minImprovement);
    }

    /**
     * An algorithm without REST server for a problem of two objectives, whose run ends on the
     * criterion or after {@code budget} results. Its four initial tasks cover every claim of these
     * tests, so it needs no operators.
     */
    static SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm(HypervolumeStagnation criterion, int budget) {
        var algorithm = new SteadyStateEvolutionaryAlgorithm<>(new Objectives(2), 4, null, null, null,
                new DominanceWithConstraintsComparator<>(), new TerminationByEvaluations(budget));
        algorithm.setStagnation(criterion);
        return algorithm;
    }

    /**
     * Posts a feasible result for the task, as {@code TaskController} does, with these
     * objectives.
     */
    static boolean post(SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm,
            ParallelTask<IntegerSolution> task, String workerId, double first, double second) {
        return algorithm.submitResult(task.getIdentifier(), workerId, t -> {
            t.getContents().objectives()[0] = first;
            t.getContents().objectives()[1] = second;
        });
    }

    // ── The front and its hypervolume ─────────────────────────────────────────

    @Test
    void theHypervolumeGrowsWithTheFrontOfTheResults() {
        HypervolumeStagnation criterion = unitBox(10, 0.0);

        assertAll(
                () -> assertTrue(criterion.record(result(0.5, 0.5))),
                () -> assertEquals(0.25, criterion.hypervolume(), DELTA),
                () -> assertTrue(criterion.record(result(0.2, 0.8))),
                () -> assertEquals(0.31, criterion.hypervolume(), DELTA, "the region both better, counted once"),
                () -> assertTrue(criterion.record(result(0.8, 0.2))),
                () -> assertEquals(0.37, criterion.hypervolume(), DELTA),
                () -> assertEquals(3, criterion.frontSize()),
                () -> assertTrue(criterion.record(result(0.4, 0.4))),
                () -> assertEquals(0.44, criterion.hypervolume(), DELTA, "(0.4, 0.4) replaces (0.5, 0.5)"),
                () -> assertEquals(3, criterion.frontSize()),
                () -> assertTrue(criterion.record(result(0.2, 0.2))),
                () -> assertEquals(0.64, criterion.hypervolume(), DELTA, "and (0.2, 0.2) all of them"),
                () -> assertEquals(1, criterion.frontSize()),
                () -> assertEquals(5, criterion.results()));
    }

    @Test
    void aResultTheFrontEqualsOrBettersAddsNothingButCounts() {
        HypervolumeStagnation criterion = unitBox(10, 0.0);
        criterion.record(result(0.5, 0.5));

        assertAll(
                () -> assertFalse(criterion.record(result(0.5, 0.5)), "equal"),
                () -> assertFalse(criterion.record(result(0.6, 0.5)), "worse in one objective"),
                () -> assertEquals(0.25, criterion.hypervolume(), DELTA),
                () -> assertEquals(1, criterion.frontSize()),
                () -> assertEquals(3, criterion.results()),
                () -> assertEquals(2, criterion.withoutImprovement()));
    }

    @Test
    void infeasibleResultsAndObjectivesThatAreNotNumbersCountButAddNothing() {
        HypervolumeStagnation criterion = unitBox(10, 0.0);

        assertAll(
                () -> assertFalse(criterion.record(evaluated(-1.0, 0.1, 0.1)), "a violated constraint"),
                () -> assertFalse(criterion.record(result(Double.NaN, 0.1))),
                () -> assertFalse(criterion.record(result(Double.NEGATIVE_INFINITY, 0.1))),
                () -> assertEquals(0.0, criterion.hypervolume()),
                () -> assertEquals(0, criterion.frontSize(), "none of them betters a later result"),
                () -> assertEquals(3, criterion.withoutImprovement()));
    }

    @Test
    void oneAndFourObjectivesAreMeasuredInTheirNormalizedBox() {
        var one = new HypervolumeStagnation(10, new double[] {0}, new double[] {10}, 0.0);
        var four = new HypervolumeStagnation(10, new double[] {0, 10, -1, 0}, new double[] {2, 30, 1, 100}, 0.0);
        one.record(result(7.5));
        one.record(result(2.5));
        four.record(result(1, 20, 0, 50));

        assertAll(
                () -> assertEquals(0.75, one.hypervolume(), DELTA, "the best value"),
                () -> assertEquals(1, one.frontSize()),
                () -> assertEquals(0.0625, four.hypervolume(), DELTA, "halfway in every objective"));
    }

    // ── When the count starts again ───────────────────────────────────────────

    @Test
    void theCriterionIsMetAfterSoManyResultsWithoutAnImprovement() {
        HypervolumeStagnation criterion = unitBox(3, 0.0);
        criterion.record(result(0.5, 0.5));
        criterion.record(result(0.6, 0.6));
        criterion.record(result(0.7, 0.7));
        boolean afterTwo = criterion.isStagnant();
        criterion.record(result(0.8, 0.8));

        assertAll(
                () -> assertFalse(afterTwo, "two results without an improvement"),
                () -> assertTrue(criterion.isStagnant(), "the third one"),
                () -> assertEquals(3, criterion.withoutImprovement()));
    }

    @Test
    void anImprovementStartsTheCountAgain() {
        HypervolumeStagnation criterion = unitBox(3, 0.0);
        criterion.record(result(0.5, 0.5));
        criterion.record(result(0.6, 0.6));
        criterion.record(result(0.7, 0.7));
        criterion.record(result(0.4, 0.4));
        criterion.record(result(0.6, 0.6));
        criterion.record(result(0.7, 0.7));
        boolean afterTwo = criterion.isStagnant();
        criterion.record(result(0.8, 0.8));

        assertAll(
                () -> assertFalse(afterTwo, "the count started again at (0.4, 0.4)"),
                () -> assertTrue(criterion.isStagnant()));
    }

    @Test
    void aGrowthNoGreaterThanTheMinimumImprovementIsNone() {
        HypervolumeStagnation strict = unitBox(3, 0.01);
        HypervolumeStagnation any = unitBox(3, 0.0);
        any.record(result(0.5, 0.5));

        assertAll(
                () -> assertTrue(strict.record(result(0.5, 0.5)), "0.25 over 0"),
                () -> assertFalse(strict.record(result(0.49, 0.5)), "0.255 is 0.005 over 0.25"),
                () -> assertEquals(1, strict.withoutImprovement()),
                () -> assertTrue(strict.record(result(0.47, 0.5)), "0.265 is 0.015 over 0.25: the growth adds up"),
                () -> assertEquals(0, strict.withoutImprovement()),
                () -> assertTrue(any.record(result(0.5 - 2e-9, 0.5)), "with 0, a growth of 1e-9 is an improvement"));
    }

    @Test
    void nothingInsideTheBoxStagnatesAtZero() {
        HypervolumeStagnation criterion = unitBox(2, 0.0);
        criterion.record(result(1.0, 0.5));
        criterion.record(result(0.5, 1.0));

        assertAll(
                () -> assertTrue(criterion.isStagnant(), "on the reference point in one objective is outside the box"),
                () -> assertEquals(0.0, criterion.hypervolume()),
                () -> assertEquals(2, criterion.frontSize(), "the front keeps them for another box"));
    }

    @Test
    void theCriterionStaysMetEvenIfALaterResultImproves() {
        HypervolumeStagnation criterion = unitBox(1, 0.0);
        criterion.record(result(2, 2));

        assertAll(
                () -> assertTrue(criterion.isStagnant()),
                () -> assertTrue(criterion.record(result(0.5, 0.5)), "an improvement"),
                () -> assertTrue(criterion.isStagnant(), "that cannot start the run again"));
    }

    // ── New settings ──────────────────────────────────────────────────────────

    @Test
    void newSettingsMeasureTheFrontInTheNewBoxAndStartTheCountAgain() {
        HypervolumeStagnation criterion = unitBox(3, 0.0);
        criterion.record(result(0.5, 0.5));
        criterion.record(result(1.5, 0.25));
        criterion.record(result(0.6, 0.6));

        criterion.reconfigure(5, new double[] {0, 0}, new double[] {2, 2}, 0.1);

        // In the new box (0.5, 0.5) normalizes to (0.25, 0.25), and (1.5, 0.25) to (0.75, 0.125).
        assertAll(
                () -> assertEquals(0.59375, criterion.hypervolume(), DELTA),
                () -> assertEquals(0, criterion.withoutImprovement(), "the count starts again"),
                () -> assertEquals(3, criterion.results()),
                () -> assertEquals(5, criterion.evaluations()),
                () -> assertEquals(0.1, criterion.minImprovement()),
                () -> assertEquals("ideal point [0.0, 0.0], reference point [2.0, 2.0]", criterion.box().toString()),
                () -> assertFalse(criterion.record(result(0.4, 0.4)), "an improvement must now exceed 0.69375"),
                () -> assertTrue(criterion.record(result(0.2, 0.2)), "0.81"));
    }

    @Test
    void aCriterionThatIsMetStaysMetWithNewSettings() {
        HypervolumeStagnation criterion = unitBox(1, 0.0);
        criterion.record(result(2, 2));

        criterion.reconfigure(10, new double[] {0, 0}, new double[] {4, 4}, 0.0);

        assertAll(
                () -> assertTrue(criterion.isStagnant()),
                () -> assertEquals(0.25, criterion.hypervolume(), DELTA, "(2, 2) is inside the new box"));
    }

    // ── Wrong settings and results ────────────────────────────────────────────

    @Test
    void wrongSettingsAreRejectedWithTheReason() {
        double[] ideal = {0, 0};
        double[] reference = {1, 1};

        assertAll(
                () -> assertEquals("evaluations must be at least 1, got 0", assertThrows(IllegalArgumentException.class,
                        () -> new HypervolumeStagnation(0, ideal, reference, 0.0)).getMessage()),
                () -> assertEquals("minImprovement must be a number of at least 0, got -0.1",
                        assertThrows(IllegalArgumentException.class,
                                () -> new HypervolumeStagnation(1, ideal, reference, -0.1)).getMessage()),
                () -> assertEquals("minImprovement must be a number of at least 0, got NaN",
                        assertThrows(IllegalArgumentException.class,
                                () -> new HypervolumeStagnation(1, ideal, reference, Double.NaN)).getMessage()),
                () -> assertEquals("minImprovement must be a number of at least 0, got Infinity",
                        assertThrows(IllegalArgumentException.class, () -> new HypervolumeStagnation(1, ideal,
                                reference, Double.POSITIVE_INFINITY)).getMessage()),
                () -> assertEquals("the reference point must be greater than the ideal point in every objective, got "
                        + "[0.0, 0.0] and [1.0, 0.0]", assertThrows(IllegalArgumentException.class,
                        () -> new HypervolumeStagnation(1, ideal, new double[] {1, 0}, 0.0)).getMessage()));
    }

    @Test
    void wrongNewSettingsChangeNothing() {
        HypervolumeStagnation criterion = unitBox(3, 0.0);
        criterion.record(result(0.5, 0.5));
        criterion.record(result(0.6, 0.6));

        assertAll(
                () -> assertEquals("the box has 2 objectives, the new points 3", assertThrows(
                        IllegalArgumentException.class, () -> criterion.reconfigure(3, new double[] {0, 0, 0},
                                new double[] {1, 1, 1}, 0.0)).getMessage()),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> criterion.reconfigure(0, new double[] {0, 0}, new double[] {2, 2}, 0.0)),
                () -> assertEquals(3, criterion.evaluations()),
                () -> assertEquals("ideal point [0.0, 0.0], reference point [1.0, 1.0]", criterion.box().toString()),
                () -> assertEquals(1, criterion.withoutImprovement(), "the count goes on"));
    }

    @Test
    void aResultWithAnotherNumberOfObjectivesIsRejectedAndNotRecorded() {
        HypervolumeStagnation criterion = unitBox(3, 0.0);

        var exception = assertThrows(IllegalArgumentException.class, () -> criterion.record(result(0.5, 0.5, 0.5)));

        assertAll(
                () -> assertEquals("the box has 2 objectives, but a result has 3", exception.getMessage()),
                () -> assertEquals(0, criterion.results()));
    }

    @Test
    void anAlgorithmRefusesABoxWithAnotherNumberOfObjectives() {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(null, 100);
        var criterion = new HypervolumeStagnation(3, new double[] {0, 0, 0}, new double[] {1, 1, 1}, 0.0);

        var exception = assertThrows(IllegalArgumentException.class, () -> algorithm.setStagnation(criterion));

        assertAll(
                () -> assertEquals("the box of the stagnation criterion has 3 objectives, but the problem has 2",
                        exception.getMessage()),
                () -> assertNull(algorithm.getStagnation(), "nothing changes"));
    }

    @Test
    void theDescriptionGivesTheSettings() {
        var criterion = new HypervolumeStagnation(3000, new double[] {0, 0}, new double[] {1, 2}, 0.0);

        assertEquals("no growth of the hypervolume over 0.0 in 3000 evaluations, in the box of ideal point [0.0, 0.0], "
                + "reference point [1.0, 2.0]", criterion.describe());
    }

    // ── How the run ends ──────────────────────────────────────────────────────

    @Test
    void theRunEndsOnceTheCriterionIsMet() throws InterruptedException {
        HypervolumeStagnation criterion = unitBox(2, 0.0);
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(criterion, 100);
        Thread thread = start(algorithm);
        List<ParallelTask<IntegerSolution>> tasks = List.of(algorithm.claimNextTask("w1", 1),
                algorithm.claimNextTask("w2", 1), algorithm.claimNextTask("w3", 1), algorithm.claimNextTask("w4", 1));

        assertTrue(post(algorithm, tasks.get(0), "w1", 0.5, 0.5));
        assertTrue(post(algorithm, tasks.get(1), "w2", 0.6, 0.6));
        assertTrue(post(algorithm, tasks.get(2), "w3", 0.7, 0.7));
        awaitEnd(thread);

        assertAll(
                () -> assertSame(criterion, algorithm.getStagnation()),
                () -> assertEquals(3, algorithm.getEvaluations(), "the result that meets the criterion is processed"),
                () -> assertEquals(3, criterion.results(), "every result the algorithm processes is recorded"),
                () -> assertTrue(algorithm.runEnded()),
                () -> assertFalse(algorithm.isStopRequested(), "an end, not a stop"),
                () -> assertFalse(post(algorithm, tasks.get(3), "w4", 0.1, 0.1),
                        "a later result gets 404, as after the budget"));
    }

    @Test
    void restThreadsSeeTheRunFinishedAsSoonAsTheCriterionIsMet() throws InterruptedException {
        // The algorithm thread is held after it processes the result that meets the criterion,
        // before its next check of the stopping condition.
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(unitBox(1, 0.0), 100);
        CountDownLatch processing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        algorithm.observable().register((observable, attributes) -> {
            if (algorithm.getEvaluations() == 1) {
                processing.countDown();
                try {
                    release.await(TIMEOUT_S, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        Thread thread = start(algorithm);
        ParallelTask<IntegerSolution> task = algorithm.claimNextTask("w1", 1);

        assertTrue(post(algorithm, task, "w1", 2, 2));
        assertTrue(processing.await(TIMEOUT_S, TimeUnit.SECONDS), "the result never reached the algorithm");
        boolean finished = algorithm.isFinished();
        boolean ended = algorithm.runEnded();
        release.countDown();
        awaitEnd(thread);

        assertTrue(finished, "REST threads tell the workers to stop at once");
        assertFalse(ended, "while the loop still takes results until its next check");
        assertTrue(algorithm.runEnded());
    }

    @Test
    void withoutACriterionOnlyTheBudgetEndsTheRun() throws InterruptedException {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(null, 3);
        Thread thread = start(algorithm);
        List<ParallelTask<IntegerSolution>> tasks = List.of(algorithm.claimNextTask("w1", 1),
                algorithm.claimNextTask("w2", 1), algorithm.claimNextTask("w3", 1));

        for (int i = 0; i < 3; i++) {
            assertTrue(post(algorithm, tasks.get(i), "w" + (i + 1), 2, 2), "nothing inside any box");
        }
        awaitEnd(thread);

        assertAll(
                () -> assertNull(algorithm.getStagnation()),
                () -> assertEquals(3, algorithm.getEvaluations(), "the budget ends it"));
    }
}
