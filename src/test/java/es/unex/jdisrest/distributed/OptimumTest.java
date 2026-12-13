package es.unex.jdisrest.distributed;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.uma.jmetal.component.catalogue.common.termination.impl.TerminationByEvaluations;
import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.problem.Problem;
import org.uma.jmetal.solution.integersolution.IntegerSolution;
import org.uma.jmetal.solution.integersolution.impl.DefaultIntegerSolution;
import org.uma.jmetal.util.bounds.Bounds;
import org.uma.jmetal.util.comparator.dominanceComparator.impl.DominanceWithConstraintsComparator;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static es.unex.jdisrest.distributed.SteadyStateEvolutionaryAlgorithmTest.awaitEnd;
import static es.unex.jdisrest.distributed.SteadyStateEvolutionaryAlgorithmTest.start;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The optimum a problem declares ({@link KnownOptimum}): which values {@link Optimum} accepts,
 * which solutions reach it, and how a steady-state run ends on the first result that does, tested
 * on algorithms built without their REST server.
 */
class OptimumTest {

    /** Longest wait for the algorithm thread; a test that reaches it fails. */
    private static final long TIMEOUT_S = 10;

    // ── Fixtures ──────────────────────────────────────────────────────────────

    /**
     * A problem of two integer variables and one constraint that declares {@code optimum}, with as
     * many objectives as it has values unless {@code objectives} says otherwise.
     */
    static final class ProblemWithOptimum implements Problem<IntegerSolution>, KnownOptimum {
        private final int objectives;
        private final double[] optimum;

        ProblemWithOptimum(int objectives, double[] optimum) {
            this.objectives = objectives;
            this.optimum = optimum;
        }

        ProblemWithOptimum(double... optimum) {
            this(optimum.length, optimum);
        }

        @Override public int numberOfVariables() { return 2; }
        @Override public int numberOfObjectives() { return objectives; }
        @Override public int numberOfConstraints() { return 1; }
        @Override public String name() { return "ProblemWithOptimum"; }
        @Override public IntegerSolution evaluate(IntegerSolution solution) { return solution; }
        @Override public double[] optimalObjectives() { return optimum; }

        @Override
        public IntegerSolution createSolution() {
            return new DefaultIntegerSolution(List.of(Bounds.create(0, 9), Bounds.create(0, 9)), objectives, 1);
        }
    }

    /** A solution of {@code problem} with these objectives and constraint value. */
    static IntegerSolution evaluated(Problem<IntegerSolution> problem, double constraint, double... objectives) {
        IntegerSolution solution = problem.createSolution();
        System.arraycopy(objectives, 0, solution.objectives(), 0, objectives.length);
        solution.constraints()[0] = constraint;
        return solution;
    }

    /**
     * An algorithm without REST server for a problem with one objective whose optimum is
     * {@code optimum}, and whose run otherwise ends after {@code budget} results. Its four initial
     * tasks cover every claim of these tests, so it needs no operators.
     */
    static SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm(double optimum, int budget) {
        return new SteadyStateEvolutionaryAlgorithm<>(new ProblemWithOptimum(optimum), 4, null, null, null,
                new DominanceWithConstraintsComparator<>(), new TerminationByEvaluations(budget));
    }

    /** Posts a feasible result for the task, as {@code TaskController} does, with this objective. */
    static boolean post(SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm,
            ParallelTask<IntegerSolution> task, String workerId, double objective) {
        return algorithm.submitResult(task.getIdentifier(), workerId, t -> t.getContents().objectives()[0] = objective);
    }

    // ── What a problem may declare ────────────────────────────────────────────

    @Test
    void aProblemThatDeclaresNothingHasNoOptimum() {
        Problem<IntegerSolution> plain = new RestWorkerTest.TestProblem<>(
                () -> AbstractMasterTest.intSolution(1, 2), s -> { });

        assertNull(Optimum.of(plain));
    }

    static Stream<double[]> wrongOptima() {
        return Stream.of(null, new double[]{0.0}, new double[]{0.0, 0.0, 0.0}, new double[]{0.0, Double.NaN},
                new double[]{Double.NEGATIVE_INFINITY, 0.0});
    }

    @ParameterizedTest
    @MethodSource("wrongOptima")
    void anOptimumNeedsOneFiniteValuePerObjective(double[] values) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Optimum.of(new ProblemWithOptimum(2, values)));

        assertTrue(e.getMessage().startsWith("the optimum of ProblemWithOptimum must have one finite value for each"
                + " of its 2 objectives, got "), e.getMessage());
    }

    @Test
    void theOptimumIsReadOnce() {
        double[] values = {0.0, 1.0};
        Optimum optimum = Optimum.of(new ProblemWithOptimum(values));

        values[1] = 5.0;

        assertEquals("[0.0, 1.0]", optimum.toString(), "a later change to the array does not move it");
    }

    // ── Which solutions reach it ──────────────────────────────────────────────

    @Test
    void aFeasibleSolutionReachesTheOptimumWithinTheTolerance() {
        ProblemWithOptimum problem = new ProblemWithOptimum(0.0, -1.0);
        Optimum optimum = Optimum.of(problem);

        assertAll(
                () -> assertTrue(optimum.isReachedBy(evaluated(problem, 0.0, 0.0, -1.0)), "at the optimum"),
                () -> assertTrue(optimum.isReachedBy(evaluated(problem, 0.0, Optimum.TOLERANCE / 2, -1.0)),
                        "a rounding error above it"),
                () -> assertTrue(optimum.isReachedBy(evaluated(problem, 0.0, -0.5, -2.0)),
                        "below it, which a correct optimum never sees"),
                () -> assertFalse(optimum.isReachedBy(evaluated(problem, 0.0, 2 * Optimum.TOLERANCE, -1.0)),
                        "beyond the tolerance in one objective"),
                () -> assertFalse(optimum.isReachedBy(evaluated(problem, 0.0, 0.0, 0.0)), "short in the other"));
    }

    @Test
    void anInfeasibleSolutionOrAnObjectiveThatIsNotANumberReachesNothing() {
        ProblemWithOptimum problem = new ProblemWithOptimum(0.0, -1.0);
        Optimum optimum = Optimum.of(problem);

        assertAll(
                () -> assertFalse(optimum.isReachedBy(evaluated(problem, -0.1, 0.0, -1.0)), "a violated constraint"),
                () -> assertFalse(optimum.isReachedBy(evaluated(problem, 0.0, Double.NaN, -1.0)), "NaN"));
    }

    // ── How the run ends ──────────────────────────────────────────────────────

    @Test
    void theRunEndsOnceTheFirstResultThatReachesTheOptimumIsProcessed() throws InterruptedException {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(0.0, 100);
        Thread thread = start(algorithm);
        List<ParallelTask<IntegerSolution>> tasks = new ArrayList<>();
        for (String worker : List.of("w1", "w2", "w3")) {
            tasks.add(algorithm.claimNextTask(worker, 1));
        }

        assertTrue(post(algorithm, tasks.get(0), "w1", 3.0));
        assertTrue(post(algorithm, tasks.get(1), "w2", 0.0));
        awaitEnd(thread);

        assertEquals(2, algorithm.getEvaluations(), "the result that reaches the optimum is processed");
        assertTrue(algorithm.runEnded());
        assertFalse(algorithm.isStopRequested(), "an end, not a stop");
        assertFalse(post(algorithm, tasks.get(2), "w3", 1.0), "a later result gets 404, as after the budget");
        assertEquals(List.of(0.0), algorithm.getResult().stream().map(s -> s.objectives()[0]).toList(),
                "and the optimum is the result");
    }

    @Test
    void restThreadsSeeTheRunFinishedAsSoonAsAResultReachesTheOptimum() throws InterruptedException {
        // The algorithm thread is held while it processes the result that reaches the optimum,
        // before its next check of the stopping condition.
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(0.0, 100);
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

        assertTrue(post(algorithm, task, "w1", 0.0));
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
    void anOptimumNoResultReachesLeavesTheRunToItsTermination() throws InterruptedException {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(-1.0, 2);
        Thread thread = start(algorithm);
        ParallelTask<IntegerSolution> first = algorithm.claimNextTask("w1", 1);
        ParallelTask<IntegerSolution> second = algorithm.claimNextTask("w2", 1);

        assertTrue(post(algorithm, first, "w1", 0.0));
        assertTrue(post(algorithm, second, "w2", -1.0 + 2 * Optimum.TOLERANCE));
        awaitEnd(thread);

        assertEquals(2, algorithm.getEvaluations(), "the budget ends it");
    }

    @Test
    void aWrongOptimumFailsBeforeTheRestServerStarts() {
        // The server constructor reads the optimum before super(...), which starts Spring: it
        // throws at once and leaves no master behind.
        assertThrows(IllegalArgumentException.class, () -> new SteadyStateEvolutionaryAlgorithm<>("localhost", 0,
                new ProblemWithOptimum(Double.NaN), 4, null, null, null, new DominanceWithConstraintsComparator<>(),
                new TerminationByEvaluations(10), null));

        assertNull(SteadyStateMaster.getInstance());
    }
}
