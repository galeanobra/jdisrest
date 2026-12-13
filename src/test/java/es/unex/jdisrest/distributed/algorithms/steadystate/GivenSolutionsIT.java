package es.unex.jdisrest.distributed.algorithms.steadystate;

import es.unex.jdisrest.config.AlgorithmConfig;
import es.unex.jdisrest.config.ConfiguredMaster;
import es.unex.jdisrest.distributed.SteadyStateEvolutionaryAlgorithm;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.problem.multiobjective.zdt.ZDT1;
import org.uma.jmetal.solution.doublesolution.DoubleSolution;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MOEA/D and PAES started from given solutions
 * ({@link SteadyStateEvolutionaryAlgorithm#setInitialSolutions}), built by
 * {@link ConfiguredMaster#createAlgorithm} for ZDT1 with the operators of a configuration file
 * that names none: the initial tasks hold copies of the given solutions, and until the first
 * result comes back every other task holds a child of them instead of a random solution. Each
 * given solution has all its 30 variables at one value; a child of it, crossed with itself, which
 * SBX leaves as it is, and mutated with probability 1/30 per variable, keeps most of them, where
 * a random solution keeps none.
 *
 * <p>Each test builds a master with its REST server, which registers itself in the static REST
 * layer of the JVM, and shuts it down, so that the next test can build its own; {@code mvn verify}
 * runs the class in a JVM of its own, and it runs only when the system property
 * {@code jdisrest.it} is {@code true}.
 */
@EnabledIfSystemProperty(named = "jdisrest.it", matches = "true",
        disabledReason = "an integration test: mvn verify runs it in a JVM of its own; -Djdisrest.it=true runs it alone")
class GivenSolutionsIT {

    private static final String HOST = "127.0.0.1";

    /** The variables of the given solution that a child must keep at least: half of them. */
    private static final int KEPT = 15;

    @TempDir
    Path dataPath;

    private SteadyStateEvolutionaryAlgorithm<DoubleSolution> algorithm;

    @BeforeEach
    void writeToATemporaryFolderAndListenOnlyHere() {
        System.setProperty("jdisrest.dataPath", dataPath.toString());
        System.setProperty("server.address", HOST);  // only this machine can reach the master
    }

    @AfterEach
    void shutDownTheMaster() {
        if (algorithm != null) {
            algorithm.shutdown();
        }
    }

    /** The algorithm of a configuration for ZDT1, with its REST server on a free port. */
    private SteadyStateEvolutionaryAlgorithm<DoubleSolution> algorithm(String configuration) {
        ZDT1 problem = new ZDT1();
        algorithm = ConfiguredMaster.createAlgorithm(HOST, 0, problem, AlgorithmConfig.parseText(configuration, problem));
        return algorithm;
    }

    /** A solution of ZDT1 with every variable at {@code value}. */
    private static DoubleSolution filled(double value) {
        DoubleSolution solution = new ZDT1().createSolution();
        for (int i = 0; i < solution.variables().size(); i++) {
            solution.variables().set(i, value);
        }
        return solution;
    }

    /** How many variables of a solution are at {@code value}. */
    private static long kept(DoubleSolution solution, double value) {
        return solution.variables().stream().filter(variable -> variable == value).count();
    }

    /** The solutions of the next {@code count} tasks of the algorithm. */
    private static List<DoubleSolution> next(SteadyStateEvolutionaryAlgorithm<DoubleSolution> algorithm, int count) {
        List<DoubleSolution> solutions = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            solutions.add(algorithm.createNewTask().getContents());
        }
        return solutions;
    }

    @Test
    void moeadStartsFromTheGivenSolutionsAndBreedsFromThemUntilItsFirstResult() {
        SteadyStateEvolutionaryAlgorithm<DoubleSolution> moead = algorithm(
                "algorithm = moead\npopulationSize = 10\nneighborSize = 5\nmaxEvaluations = 100\n");
        DoubleSolution half = filled(0.5);
        moead.setInitialSolutions(List.of(half, half));

        List<ParallelTask<DoubleSolution>> initial = moead.createInitialTasks();
        List<DoubleSolution> children = new ArrayList<>(List.of(initial.get(1).getContents()));
        children.addAll(next(moead, 10));

        assertEquals(2, initial.size(), "one task per given solution: the other subproblems wait for offspring");
        assertEquals(half.variables(), initial.getFirst().getContents().variables());
        for (DoubleSolution child : children) {
            assertNotEquals(half.variables(), child.variables(),
                    "the duplicate initial solution and the tasks before the first result are its children");
            assertTrue(kept(child, 0.5) >= KEPT, "a child of the given solution: " + child.variables());
        }
    }

    @Test
    void paesStartsFromTheFirstGivenSolutionAndMutatesThemAllUntilItsFirstResult() {
        SteadyStateEvolutionaryAlgorithm<DoubleSolution> paes = algorithm("algorithm = paes\nmaxEvaluations = 100\n");
        paes.setInitialSolutions(List.of(filled(0.5), filled(0.25)));

        List<ParallelTask<DoubleSolution>> initial = paes.createInitialTasks();
        List<DoubleSolution> candidates = next(paes, 20);

        assertEquals(1, initial.size(), "a (1+1) strategy starts from one solution");
        assertEquals(filled(0.5).variables(), initial.getFirst().getContents().variables());
        int ofTheFirst = 0;
        int ofTheSecond = 0;
        for (DoubleSolution candidate : candidates) {
            if (kept(candidate, 0.5) >= KEPT) {
                ofTheFirst++;
            } else if (kept(candidate, 0.25) >= KEPT) {
                ofTheSecond++;
            } else {
                fail("a mutated copy of a given solution: " + candidate.variables());
            }
        }
        assertTrue(ofTheFirst > 0 && ofTheSecond > 0,
                "copies of both, picked at random: " + ofTheFirst + " and " + ofTheSecond);
    }
}
