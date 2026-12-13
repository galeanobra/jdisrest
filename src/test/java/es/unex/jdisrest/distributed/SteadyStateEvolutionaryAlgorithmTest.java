package es.unex.jdisrest.distributed;

import es.unex.jdisrest.operator.SafeCompositeCrossover;
import org.junit.jupiter.api.Test;
import org.uma.jmetal.component.catalogue.common.termination.impl.TerminationByEvaluations;
import org.uma.jmetal.operator.crossover.CrossoverOperator;
import org.uma.jmetal.operator.crossover.impl.NullCrossover;
import org.uma.jmetal.operator.mutation.MutationOperator;
import org.uma.jmetal.operator.mutation.impl.CompositeMutation;
import org.uma.jmetal.operator.mutation.impl.NullMutation;
import org.uma.jmetal.operator.selection.SelectionOperator;
import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.solution.Solution;
import org.uma.jmetal.solution.binarysolution.BinarySolution;
import org.uma.jmetal.solution.compositesolution.CompositeSolution;
import org.uma.jmetal.solution.integersolution.IntegerSolution;
import org.uma.jmetal.solution.integersolution.impl.DefaultIntegerSolution;
import org.uma.jmetal.util.binarySet.BinarySet;
import org.uma.jmetal.util.bounds.Bounds;
import org.uma.jmetal.util.comparator.dominanceComparator.impl.DominanceWithConstraintsComparator;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static es.unex.jdisrest.distributed.AbstractMasterTest.intSolution;
import static es.unex.jdisrest.distributed.AbstractMasterTest.stderrOf;
import static es.unex.jdisrest.distributed.ResultLogTest.lines;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The parts of {@link SteadyStateEvolutionaryAlgorithm} that need no REST server: how the two
 * offspring of a task are taken from whatever the crossover returns ({@code child} and
 * {@code secondChild}), the duplicate filter on binary variables, the rows of the lineage log, a
 * start from given solutions, and
 * what the master takes from the workers once the algorithm has ended its run, tested on an
 * algorithm built without its server (constructing a real one starts Spring). The rest of the
 * class is exercised end to end.
 */
class SteadyStateEvolutionaryAlgorithmTest {

    /** Longest wait for the algorithm thread; a test that reaches it fails. */
    private static final long TIMEOUT_S = 10;

    // ── Fixtures ──────────────────────────────────────────────────────────────

    /**
     * An algorithm without REST server whose run ends after {@code budget} results. Its four
     * initial tasks cover every claim of these tests, so it breeds no offspring and needs no
     * operators.
     */
    static SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm(int budget) {
        RestWorkerTest.TestProblem<IntegerSolution> problem =
            new RestWorkerTest.TestProblem<>(() -> intSolution(1, 2), s -> { });
        return new SteadyStateEvolutionaryAlgorithm<>(problem, 4, null, null, null,
            new DominanceWithConstraintsComparator<>(), new TerminationByEvaluations(budget));
    }

    /**
     * Runs the algorithm on a daemon thread and returns once its loop is blocked waiting for a
     * result, so that whatever the test does next happens while the loop waits.
     */
    static Thread start(SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm) throws InterruptedException {
        Thread thread = new Thread(algorithm::run, "algorithm-under-test");
        thread.setDaemon(true);
        thread.start();
        Instant deadline = Instant.now().plusSeconds(TIMEOUT_S);
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(Instant.now().isBefore(deadline), "the algorithm never started waiting for results");
            Thread.sleep(1);
        }
        return thread;
    }

    /** Waits for {@code run()} to return, and fails (interrupting the run) if it does not in time. */
    static void awaitEnd(Thread thread) throws InterruptedException {
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_S));
        if (thread.isAlive()) {
            thread.interrupt();
            fail("run() did not return within " + TIMEOUT_S + " s");
        }
    }

    /**
     * An algorithm without REST server whose population holds {@code members}, with their keys in
     * {@code populationSignatures}, as {@code processComputedTask} leaves them.
     */
    @SafeVarargs
    static <S extends Solution<?>> SteadyStateEvolutionaryAlgorithm<S> withPopulation(Supplier<S> factory, S... members) {
        SteadyStateEvolutionaryAlgorithm<S> algorithm = new SteadyStateEvolutionaryAlgorithm<>(
            new RestWorkerTest.TestProblem<>(factory, s -> { }), members.length, null, null, null,
            new DominanceWithConstraintsComparator<>(), new TerminationByEvaluations(10));
        synchronized (algorithm.population) {
            algorithm.population.addAll(List.of(members));
            algorithm.rebuildPopulationSignatures();
        }
        return algorithm;
    }

    /** A binary solution from the bit strings of its variables, bit 0 first. */
    static BinarySolution binary(String... values) {
        BinarySolution s = RestWorkerTest.binarySolution(Arrays.stream(values).map(String::length)
            .toArray(Integer[]::new));
        for (int i = 0; i < values.length; i++) {
            BinarySet bits = s.variables().get(i);
            for (int b = 0; b < values[i].length(); b++) {
                if (values[i].charAt(b) == '1') bits.set(b);
            }
        }
        return s;
    }

    /** Posts a result for the task, as {@code TaskController} does, with a fixed objective value. */
    static boolean post(SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm,
                        ParallelTask<IntegerSolution> task, String workerId) {
        return algorithm.submitResult(task.getIdentifier(), workerId, t -> t.getContents().objectives()[0] = 5.0);
    }

    // ── Offspring ─────────────────────────────────────────────────────────────

    @Test
    void firstTwoChildrenFeedTheTwoOffspring() {
        List<String> children = List.of("a", "b", "c");

        assertEquals("a", SteadyStateEvolutionaryAlgorithm.child(children, 0));
        assertEquals("b", SteadyStateEvolutionaryAlgorithm.child(children, 1));
    }

    @Test
    void childPastTheLastIsTheLastChild() {
        List<String> children = List.of("only");

        assertEquals("only", SteadyStateEvolutionaryAlgorithm.child(children, 0));
        assertEquals("only", SteadyStateEvolutionaryAlgorithm.child(children, 1),
                "a one-child crossover must not fail task creation");
    }

    @Test
    void secondChildOfATwoChildCrossoverNeedsNoSecondMating() {
        AtomicInteger matings = new AtomicInteger();

        assertEquals("b", SteadyStateEvolutionaryAlgorithm.secondChild(List.of("a", "b", "c"),
                () -> { matings.incrementAndGet(); return List.of("x"); }));
        assertEquals(0, matings.get(), "the random stream of a two-child crossover is unchanged");
    }

    @Test
    void singleChildCrossoverMatesASecondPairForTheSecondOffspring() {
        // With a single child for both, the two offspring would be copies that only the mutation
        // may tell apart, and the duplicate filter never compares siblings.
        AtomicInteger matings = new AtomicInteger();

        assertEquals("other", SteadyStateEvolutionaryAlgorithm.secondChild(List.of("only"),
                () -> { matings.incrementAndGet(); return List.of("other"); }));
        assertEquals(1, matings.get());
    }

    @Test
    void noChildIsAClearError() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> SteadyStateEvolutionaryAlgorithm.child(new ArrayList<String>(), 0));
        assertTrue(e.getMessage().contains("at least one child"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> SteadyStateEvolutionaryAlgorithm.child(null, 1));
        assertThrows(IllegalStateException.class,
                () -> SteadyStateEvolutionaryAlgorithm.secondChild(List.of(), () -> List.of("x")));
        assertThrows(IllegalStateException.class,
                () -> SteadyStateEvolutionaryAlgorithm.secondChild(List.of("only"), List::<String>of),
                "a second mating that yields no child fails as the first would");
    }

    // ── Lineage ───────────────────────────────────────────────────────────────

    /** Selects the members of the population two by two, in order, as the parents of a mating. */
    static final class InTurn implements SelectionOperator<List<IntegerSolution>, List<IntegerSolution>> {
        private int next;

        @Override
        public List<IntegerSolution> execute(List<IntegerSolution> population) {
            List<IntegerSolution> parents = List.of(population.get(next % population.size()),
                    population.get((next + 1) % population.size()));
            next += 2;
            return parents;
        }
    }

    /** Swaps the second variable of the two parents: a child of each, or of the first only. */
    static CrossoverOperator<IntegerSolution> swapSecond(int children) {
        return new CrossoverOperator<>() {
            @Override
            public List<IntegerSolution> execute(List<IntegerSolution> parents) {
                IntegerSolution first = (IntegerSolution) parents.get(0).copy();
                IntegerSolution second = (IntegerSolution) parents.get(1).copy();
                first.variables().set(1, parents.get(1).variables().get(1));
                second.variables().set(1, parents.get(0).variables().get(1));
                return children == 1 ? List.of(first) : List.of(first, second);
            }

            @Override public double crossoverProbability() { return 1; }
            @Override public int numberOfRequiredParents() { return 2; }
            @Override public int numberOfGeneratedChildren() { return children; }
        };
    }

    /** Adds 100 to the first variable. */
    static final MutationOperator<IntegerSolution> ADD_100 = new MutationOperator<>() {
        @Override
        public IntegerSolution execute(IntegerSolution solution) {
            solution.variables().set(0, solution.variables().get(0) + 100);
            return solution;
        }

        @Override public double mutationProbability() { return 1; }
    };

    /**
     * An algorithm without REST server that writes to {@code lineage}, whose population holds four
     * members known to the log as tasks 1 to 4, {@code (i, 10 i)} with objective {@code 5 - i}.
     */
    static SteadyStateEvolutionaryAlgorithm<IntegerSolution> bred(CrossoverOperator<IntegerSolution> crossover,
                                                                  Lineage lineage) {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = new SteadyStateEvolutionaryAlgorithm<>(
            new RestWorkerTest.TestProblem<>(() -> intSolution(0, 0), s -> { }), 4, crossover, ADD_100, new InTurn(),
            new DominanceWithConstraintsComparator<>(), new TerminationByEvaluations(100));
        synchronized (algorithm.population) {
            for (int i = 1; i <= 4; i++) {
                IntegerSolution member = intSolution(i, 10 * i);
                member.objectives()[0] = 5 - i;
                member.attributes().put(Lineage.IDENTIFIER, (long) i);
                algorithm.population.add(member);
            }
            algorithm.rebuildPopulationSignatures();
        }
        algorithm.setLineage(lineage);
        return algorithm;
    }

    /** The task of the solution whose first variable is {@code first}. */
    static long taskOf(List<ParallelTask<IntegerSolution>> tasks, int first) {
        return tasks.stream().filter(task -> task.getContents().variables().getFirst() == first).findFirst()
            .orElseThrow().getIdentifier();
    }

    @Test
    void theInitialSolutionsAndTheRandomOnesAreNotedWithoutParents() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        List<ParallelTask<IntegerSolution>> initial;
        ParallelTask<IntegerSolution> random;
        try (Lineage lineage = new Lineage(output, "test")) {
            SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(10);
            algorithm.setLineage(lineage);
            initial = algorithm.createInitialTasks();
            random = algorithm.createNewTask();  // with an empty population, a random solution
        }

        List<String> expected = new ArrayList<>(List.of(Lineage.HEADER));
        initial.forEach(task -> expected.add("c," + task.getIdentifier() + ",0,initial,,,,,,,1 2"));
        expected.add("c," + random.getIdentifier() + ",0,random,,,,,,,1 2");
        assertAll(
            () -> assertEquals(4, initial.size()),
            () -> assertEquals(expected, lines(output.toByteArray())),
            () -> assertEquals(initial.getFirst().getIdentifier(), Lineage.identifier(initial.getFirst().getContents()),
                "each solution keeps its task"));
    }

    @Test
    void bothOffspringAreNotedWithTheirParentsAndWhatTheVariationDidToThem() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        List<ParallelTask<IntegerSolution>> tasks = new ArrayList<>();
        try (Lineage lineage = new Lineage(output, "test")) {
            SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = bred(swapSecond(2), lineage);
            tasks.add(algorithm.createNewTask());
            tasks.add(algorithm.pendingTaskQueue.poll());
        }

        // The children of (1, 10) and (2, 20) swap their second variable; the mutation adds 100
        // to the first.
        assertEquals(List.of(Lineage.HEADER,
                "c," + taskOf(tasks, 101) + ",0,offspring,1,2,12,0,,,101 20",
                "c," + taskOf(tasks, 102) + ",0,offspring,1,2,21,0,,,102 10"),
            lines(output.toByteArray()));
    }

    @Test
    void theSecondOffspringOfASingleChildCrossoverIsNotedWithTheParentsOfItsOwnMating() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        List<ParallelTask<IntegerSolution>> tasks = new ArrayList<>();
        try (Lineage lineage = new Lineage(output, "test")) {
            SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = bred(swapSecond(1), lineage);
            tasks.add(algorithm.createNewTask());
            tasks.add(algorithm.pendingTaskQueue.poll());
        }

        assertEquals(List.of(Lineage.HEADER,
                "c," + taskOf(tasks, 101) + ",0,offspring,1,2,12,0,,,101 20",
                "c," + taskOf(tasks, 103) + ",0,offspring,3,4,12,0,,,103 40"),
            lines(output.toByteArray()), "the second mating selects members 3 and 4");
    }

    @Test
    void eachResultIsNotedWithWhetherItEnteredThePopulationAndWhichMemberLeftIt() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ParallelTask<IntegerSolution> better;
        ParallelTask<IntegerSolution> worse;
        try (Lineage lineage = new Lineage(output, "test")) {
            SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = bred(swapSecond(2), lineage);
            better = algorithm.createNewTask();
            worse = algorithm.pendingTaskQueue.poll();
            better.getContents().objectives()[0] = 0;
            worse.getContents().objectives()[0] = 10;

            algorithm.processResult(better);
            algorithm.processResult(worse);
        }

        List<String> lines = lines(output.toByteArray());
        assertEquals(List.of("r," + better.getIdentifier() + ",1,,,,,,1,1,0.0",
                "r," + worse.getIdentifier() + ",2,,,,,,0,,10.0"), lines.subList(3, lines.size()),
            "the better result takes the place of task 1, the worst member; the worse one does not enter");
    }

    // ── Given initial solutions ───────────────────────────────────────────────

    /**
     * An algorithm without REST server for solutions of two integers, which crosses them with
     * {@link #swapSecond swapSecond(2)}, mutates them with {@code mutation} and starts from
     * {@code given}. Its population is empty until a result comes back, so it cannot mate yet.
     */
    static SteadyStateEvolutionaryAlgorithm<IntegerSolution> startedFrom(MutationOperator<IntegerSolution> mutation,
                                                                         IntegerSolution... given) {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = new SteadyStateEvolutionaryAlgorithm<>(
            new RestWorkerTest.TestProblem<>(() -> intSolution(0, 0), s -> { }), 4, swapSecond(2), mutation,
            new InTurn(), new DominanceWithConstraintsComparator<>(), new TerminationByEvaluations(100));
        algorithm.setInitialSolutions(List.of(given));
        return algorithm;
    }

    /** The variables of the solution of each task. */
    static List<List<Integer>> variables(List<ParallelTask<IntegerSolution>> tasks) {
        return tasks.stream().map(task -> task.getContents().variables()).toList();
    }

    /** The next {@code count} tasks of an algorithm. */
    static <S extends Solution<?>> List<ParallelTask<S>> next(SteadyStateEvolutionaryAlgorithm<S> algorithm, int count) {
        List<ParallelTask<S>> tasks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            tasks.add(algorithm.createNewTask());
        }
        return tasks;
    }

    @Test
    void theInitialTasksHoldCopiesOfEveryGivenSolutionHoweverManyTheAlgorithmAsksFor() {
        IntegerSolution first = intSolution(1, 10);
        IntegerSolution second = intSolution(2, 20);
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = startedFrom(ADD_100, first, second);
        first.variables().set(0, 7);  // after the call: the run keeps what it was given
        List<ParallelTask<IntegerSolution>> initial = new ArrayList<>();

        String log = stderrOf(() -> initial.addAll(algorithm.createInitialTasks()));

        assertAll(
            () -> assertEquals(List.of(List.of(1, 10), List.of(2, 20)), variables(initial),
                "both of them, though the population holds four"),
            () -> assertNotSame(second, initial.get(1).getContents()),
            () -> assertTrue(log.contains("The run starts from the solutions given to it: 2 (the algorithm asks for 4)"),
                log));
    }

    @Test
    void untilThePopulationCanMateEachTaskHoldsAChildOfTheGivenSolutions() {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm =
            startedFrom(ADD_100, intSolution(1, 10), intSolution(2, 20));
        algorithm.createInitialTasks();

        Set<List<Integer>> children = new HashSet<>(variables(next(algorithm, 20)));

        // The child of (a, x) and (b, y) is (a + 100, y): the crossover gives it the second
        // variable of the second parent, the mutation adds 100 to the first; a random solution
        // of this problem would be (0, 0).
        assertTrue(Set.of(List.of(101, 10), List.of(101, 20), List.of(102, 10), List.of(102, 20)).containsAll(children),
            children.toString());
        assertTrue(children.size() > 1, "parents picked at random: " + children);
    }

    @Test
    void aChildThatRepeatsAGivenSolutionIsBredAgain() {
        // Without a mutation, a child of a solution with itself repeats it; the children of the
        // two solutions with each other, (1, 20) and (2, 10), repeat neither.
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm =
            startedFrom(new NullMutation<>(), intSolution(1, 10), intSolution(2, 20));
        algorithm.createInitialTasks();

        Set<List<Integer>> children = new HashSet<>(variables(next(algorithm, 20)));

        assertTrue(Set.of(List.of(1, 20), List.of(2, 10)).containsAll(children), children.toString());
    }

    @Test
    void aChildThatStillRepeatsAGivenSolutionAfter1000AttemptsIsUsedWithAWarning() {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = startedFrom(new NullMutation<>(), intSolution(1, 10));
        algorithm.createInitialTasks();
        List<ParallelTask<IntegerSolution>> tasks = new ArrayList<>();

        String log = stderrOf(() -> tasks.addAll(next(algorithm, 1)));

        assertEquals(List.of(List.of(1, 10)), variables(tasks), "the only child of a solution with itself");
        assertTrue(log.contains("Could not breed a non-duplicate child of the given solutions after 1000 retries, "
            + "using the last one"), log);
    }

    @Test
    void theChildrenOfGivenCompositesKeepTheirValuesInAFrozenSegment() {
        // The first segment frozen with the null operators of jMetal, as Variation builds them for
        // a frozen segment; the second crossed and mutated.
        SteadyStateEvolutionaryAlgorithm<CompositeSolution> algorithm = new SteadyStateEvolutionaryAlgorithm<>(
            new RestWorkerTest.TestProblem<>(() -> new CompositeSolution(List.of(intSolution(0, 0), intSolution(0, 0))),
                s -> { }), 4,
            new SafeCompositeCrossover(List.of(new NullCrossover<IntegerSolution>(), swapSecond(2))),
            new CompositeMutation(List.of(new NullMutation<IntegerSolution>(), ADD_100)), null,
            new DominanceWithConstraintsComparator<>(), new TerminationByEvaluations(100));
        algorithm.setInitialSolutions(List.of(
            new CompositeSolution(List.of(intSolution(1, 10), intSolution(5, 50))),
            new CompositeSolution(List.of(intSolution(2, 20), intSolution(6, 60)))));
        algorithm.createInitialTasks();

        for (ParallelTask<CompositeSolution> task : next(algorithm, 20)) {
            List<Integer> frozen = ((IntegerSolution) task.getContents().variables().get(0)).variables();
            List<Integer> varied = ((IntegerSolution) task.getContents().variables().get(1)).variables();
            assertTrue(Set.of(List.of(1, 10), List.of(2, 20)).contains(frozen), "the segment of a given solution: " + frozen);
            assertTrue(Set.of(105, 106).contains(varied.get(0)) && Set.of(50, 60).contains(varied.get(1)),
                "crossed and mutated: " + varied);
        }
    }

    @Test
    void theChildrenOfTheGivenSolutionsAreNotedAsOffspringOfTheirInitialTasks() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        List<ParallelTask<IntegerSolution>> initial;
        ParallelTask<IntegerSolution> child;
        try (Lineage lineage = new Lineage(output, "test")) {
            SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm =
                startedFrom(ADD_100, intSolution(1, 10), intSolution(2, 20));
            algorithm.setLineage(lineage);
            initial = algorithm.createInitialTasks();
            child = algorithm.createNewTask();
        }

        // The child of (a, x) and (b, y) is (a + 100, y), so its values name its parents, which
        // are the same solution half the time.
        long first = initial.get(0).getIdentifier();
        long second = initial.get(1).getIdentifier();
        List<Integer> values = child.getContents().variables();
        long parent1 = values.get(0) == 101 ? first : second;
        long parent2 = values.get(1) == 10 ? first : second;
        assertEquals(List.of(Lineage.HEADER,
                "c," + first + ",0,initial,,,,,,,1 10",
                "c," + second + ",0,initial,,,,,,,2 20",
                "c," + child.getIdentifier() + ",0,offspring," + parent1 + "," + parent2 + ","
                    + (parent1 == parent2 ? "==" : "12") + ",0,,," + values.get(0) + " " + values.get(1)),
            lines(output.toByteArray()));
    }

    @Test
    void givenSolutionsThatDoNotFitTheProblemAreRefusedAndChangeNothing() {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = startedFrom(ADD_100, intSolution(1, 10));
        IntegerSolution twoObjectives = new DefaultIntegerSolution(List.of(Bounds.create(0, 10), Bounds.create(0, 10)), 2, 0);
        List<IntegerSolution> withANull = new ArrayList<>(List.of(intSolution(3, 30)));
        withANull.add(null);

        assertAll(
            () -> assertEquals("no initial solution: give at least one, or null to start as usual",
                assertThrows(IllegalArgumentException.class, () -> algorithm.setInitialSolutions(List.of())).getMessage()),
            () -> assertEquals("initial solution 1 is null",
                assertThrows(IllegalArgumentException.class, () -> algorithm.setInitialSolutions(withANull)).getMessage()),
            () -> assertEquals("initial solution 1 does not fit TestProblem: its variables are int (3), where those "
                    + "of the problem are int (2)",
                assertThrows(IllegalArgumentException.class,
                    () -> algorithm.setInitialSolutions(List.of(intSolution(3, 30), intSolution(4, 40, 400)))).getMessage()),
            () -> assertEquals("initial solution 0 does not fit TestProblem: its number of objectives is 2, not 1",
                assertThrows(IllegalArgumentException.class,
                    () -> algorithm.setInitialSolutions(List.of(twoObjectives))).getMessage()),
            () -> assertEquals(List.of(List.of(1, 10)), variables(algorithm.createInitialTasks()),
                "the solutions given before"));
    }

    @Test
    void givenSolutionsOfAnotherEncodingAreRefused() {
        SteadyStateEvolutionaryAlgorithm<CompositeSolution> algorithm = new SteadyStateEvolutionaryAlgorithm<>(
            new RestWorkerTest.TestProblem<>(() -> new CompositeSolution(List.of(intSolution(0), binary("000", "00"))),
                s -> { }), 4, null, null, null, new DominanceWithConstraintsComparator<>(),
            new TerminationByEvaluations(100));

        assertEquals("initial solution 0 does not fit TestProblem: its variables are a composite of int (1), "
                + "binary (4, bits [2, 2]), where those of the problem are a composite of int (1), binary (5, bits [3, 2])",
            assertThrows(IllegalArgumentException.class, () -> algorithm.setInitialSolutions(
                List.of(new CompositeSolution(List.of(intSolution(1), binary("01", "10")))))).getMessage());
    }

    @Test
    void withoutGivenSolutionsTheRunStartsAsUsual() {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = startedFrom(ADD_100, intSolution(1, 10));

        algorithm.setInitialSolutions(null);

        assertEquals(List.of(List.of(0, 0), List.of(0, 0), List.of(0, 0), List.of(0, 0)),
            variables(algorithm.createInitialTasks()), "random solutions of the problem");
        assertEquals(List.of(List.of(0, 0)), variables(next(algorithm, 1)), "and a random one before the first result");
    }

    // ── Task identifiers ──────────────────────────────────────────────────────

    @Test
    void taskIdentifiersFollowEachOtherFromARandomStartBelowTwoToThe40() {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(10);
        long first = algorithm.createTaskIdentifier();

        assertEquals(first + 1, algorithm.createTaskIdentifier(), "unique and increasing within the run");
        assertTrue(first >= 0 && first < 1L << 40, "exact as a JSON double, with room for any run: " + first);
        assertNotEquals(first, algorithm(10).createTaskIdentifier(),
            "another run starts elsewhere, so a late result of this one names no task of it (fails once in 2^40)");
    }

    // ── Duplicate filter ──────────────────────────────────────────────────────

    @Test
    void duplicateFilterComparesTheBitsOfBinaryVariables() {
        SteadyStateEvolutionaryAlgorithm<BinarySolution> algorithm =
            withPopulation(() -> binary("000", "00000"), binary("101", "00110"), binary("111", "00000"));

        assertTrue(algorithm.solutionInThePopulation(binary("101", "00110")), "the same bits in another solution");
        assertFalse(algorithm.solutionInThePopulation(binary("101", "00111")), "one bit apart");
        assertFalse(algorithm.solutionInThePopulation(binary("000", "00000")));
    }

    @Test
    void keyOfAMemberDoesNotFollowItsBitsWhenAMutationFlipsThemInPlace() {
        BinarySolution member = binary("101", "00110");
        SteadyStateEvolutionaryAlgorithm<BinarySolution> algorithm =
            withPopulation(() -> binary("000", "00000"), member, binary("111", "00000"));

        member.variables().get(1).flip(4);  // as BitFlipMutation does, on the live BinarySet

        assertTrue(algorithm.solutionInThePopulation(binary("101", "00110")),
            "the stored key is a copy of the bits: one holding the live set would no longer be found");
        assertFalse(algorithm.solutionInThePopulation(binary("101", "00111")));
        synchronized (algorithm.population) {
            algorithm.rebuildPopulationSignatures();
        }
        assertTrue(algorithm.solutionInThePopulation(binary("101", "00111")), "until the keys are rebuilt");
    }

    @Test
    void duplicateFilterComparesEverySegmentOfAnIntegerAndBinaryComposite() {
        Supplier<CompositeSolution> zero = () -> new CompositeSolution(List.of(intSolution(0), binary("00")));
        SteadyStateEvolutionaryAlgorithm<CompositeSolution> algorithm = withPopulation(zero,
            new CompositeSolution(List.of(intSolution(3), binary("01"))), zero.get());

        assertTrue(algorithm.solutionInThePopulation(new CompositeSolution(List.of(intSolution(3), binary("01")))));
        assertFalse(algorithm.solutionInThePopulation(new CompositeSolution(List.of(intSolution(3), binary("11")))),
            "the same integers, other bits");
        assertFalse(algorithm.solutionInThePopulation(new CompositeSolution(List.of(intSolution(4), binary("01")))));
    }

    // ── End of the run ────────────────────────────────────────────────────────

    @Test
    void resultAfterTheRunHasEndedOnItsStoppingCriterionIsRefused() throws InterruptedException {
        // Two workers evaluate at once and the first result spends the budget: the loop ends,
        // and nobody would process the second result.
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(1);
        Thread thread = start(algorithm);
        ParallelTask<IntegerSolution> first = algorithm.claimNextTask("w1", 1);
        ParallelTask<IntegerSolution> second = algorithm.claimNextTask("w2", 1);

        assertTrue(post(algorithm, first, "w1"));
        awaitEnd(thread);

        assertFalse(post(algorithm, second, "w2"), "the worker gets 404");
        assertTrue(algorithm.getCompletedTaskQueue().isEmpty(), "not queued for the algorithm");
        assertEquals(1, algorithm.getEvaluations(), "the algorithm used the budget, and not one more");
        assertTrue(algorithm.runEnded());
        assertFalse(algorithm.isStopRequested(), "a normal end is not turned into a stop");
    }

    @Test
    void resultIsAcceptedUntilTheLoopHasNoticedItsStoppingCriterion() throws InterruptedException {
        // A criterion already met when it is installed: REST threads see the run finished at
        // once, but the loop, waiting for a result, only notices it when the next one arrives.
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(100);
        Thread thread = start(algorithm);
        ParallelTask<IntegerSolution> first = algorithm.claimNextTask("w1", 1);
        ParallelTask<IntegerSolution> second = algorithm.claimNextTask("w2", 1);
        assertTrue(algorithm.setTermination(new TerminationByEvaluations(0)));

        assertTrue(algorithm.isFinished(), "REST threads see the criterion met");
        assertFalse(algorithm.runEnded(), "but the loop has not noticed it yet");
        assertTrue(post(algorithm, first, "w1"), "so the result that lets it notice is accepted");
        awaitEnd(thread);

        assertEquals(1, algorithm.getEvaluations(), "and used");
        assertFalse(post(algorithm, second, "w2"), "once run() has returned, the next one is refused");
        assertTrue(algorithm.runEnded());
    }

    @Test
    void runStoppedBeforeItsFirstResultHasAnEmptyResult() throws InterruptedException {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(100);
        Thread thread = start(algorithm);

        stderrOf(algorithm::requestStop);
        awaitEnd(thread);

        assertEquals(0, algorithm.getEvaluations());
        assertEquals(List.of(), algorithm.getResult(), "no solution, and no exception from the empty archive");
    }

    @Test
    void resultAfterAStoppedRunHasEndedIsRefused() throws InterruptedException {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(100);
        Thread thread = start(algorithm);
        ParallelTask<IntegerSolution> task = algorithm.claimNextTask("w1", 1);

        stderrOf(algorithm::requestStop);
        awaitEnd(thread);

        assertFalse(post(algorithm, task, "w1"));
        assertTrue(algorithm.getCompletedTaskQueue().isEmpty());
        assertEquals(0, algorithm.getEvaluations());
        assertTrue(algorithm.runEnded(), "a run ended by a stop has ended too");
    }

    @Test
    void failureReportAfterTheRunHasEndedCountsNothing() throws InterruptedException {
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(1);
        algorithm.setMaxTaskFailures(1);  // a counted failure would discard the task at once
        Thread thread = start(algorithm);
        ParallelTask<IntegerSolution> first = algorithm.claimNextTask("w1", 1);
        ParallelTask<IntegerSolution> second = algorithm.claimNextTask("w2", 1);
        assertTrue(post(algorithm, first, "w1"));
        awaitEnd(thread);
        int pending = algorithm.getPendingTaskQueue().size();

        String log = stderrOf(() -> assertFalse(algorithm.failInFlightTask(second.getIdentifier(), "w2"),
            "not counted, as a result would not be"));

        assertTrue(algorithm.inFlightTasks.isEmpty(), "the task leaves flight");
        assertEquals(pending, algorithm.getPendingTaskQueue().size(), "not requeued");
        assertEquals(0, algorithm.getDiscardedTaskCount(), "not discarded");
        assertEquals("", log);
    }

    @Test
    void taskIsNotHandedOutOnceTheRunHasEnded() throws InterruptedException {
        // The initial tasks the run did not need are still queued: a request that passed the
        // controller's check just before the end must not get one, since its result would be
        // refused.
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(1);
        Thread thread = start(algorithm);
        ParallelTask<IntegerSolution> first = algorithm.claimNextTask("w1", 1);
        assertTrue(post(algorithm, first, "w1"));
        awaitEnd(thread);
        assertFalse(algorithm.getPendingTaskQueue().isEmpty());

        assertNull(algorithm.claimNextTask("w2", 1), "204, then 410 on the next request");
        assertTrue(algorithm.inFlightTasks.isEmpty());
    }

    @Test
    void resultsStillQueuedWhenTheRunEndsAreTheOnlyOnesLeftUnused() throws Exception {
        // Two results arrive while the algorithm thread is still busy with the one that spends the
        // budget: both are accepted, since the loop has not noticed the end yet, and neither is
        // ever processed. This pins the end state the status endpoints rely on when they report
        // accepted minus queued once the master needs no more results: the results left unused
        // are exactly those still queued. The reported value itself is not checked here, since
        // MasterFacade reads it from a registered master, which no unit test sets up; the
        // integration tests (EndOfRunScenario) check it over HTTP.
        SteadyStateEvolutionaryAlgorithm<IntegerSolution> algorithm = algorithm(1);
        CountDownLatch processing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        algorithm.observable().register((observable, attributes) -> {
            if (algorithm.getEvaluations() == 1) {  // after the first result, before the loop checks
                processing.countDown();
                try {
                    release.await(TIMEOUT_S, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        Thread thread = start(algorithm);
        List<ParallelTask<IntegerSolution>> tasks = new ArrayList<>();
        for (String worker : List.of("w1", "w2", "w3")) {
            tasks.add(algorithm.claimNextTask(worker, 1));
        }

        assertTrue(post(algorithm, tasks.get(0), "w1"));
        assertTrue(processing.await(TIMEOUT_S, TimeUnit.SECONDS), "the first result never reached the algorithm");
        assertFalse(algorithm.needsNoMoreResults(), "the loop has not noticed the end yet");
        assertTrue(post(algorithm, tasks.get(1), "w2"), "so the results that arrive now are accepted");
        assertTrue(post(algorithm, tasks.get(2), "w3"));
        release.countDown();
        awaitEnd(thread);
        int accepted = 3;

        assertTrue(algorithm.needsNoMoreResults());
        assertEquals(1, algorithm.getEvaluations());
        assertEquals(2, algorithm.getCompletedTaskQueue().size(), "the two late ones were never taken");
        assertEquals(algorithm.getEvaluations(), accepted - algorithm.getCompletedTaskQueue().size(),
            "accepted minus queued is what the algorithm used");
    }
}
