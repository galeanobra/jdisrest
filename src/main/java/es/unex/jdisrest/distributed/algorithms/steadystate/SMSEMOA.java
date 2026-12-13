package es.unex.jdisrest.distributed.algorithms.steadystate;

import es.unex.jdisrest.distributed.SteadyStateEvolutionaryAlgorithm;
import es.unex.jdisrest.operator.NaryTournamentSelection;
import es.unex.jdisrest.util.Log;
import org.uma.jmetal.component.catalogue.common.termination.Termination;
import org.uma.jmetal.operator.crossover.CrossoverOperator;
import org.uma.jmetal.operator.mutation.MutationOperator;
import org.uma.jmetal.parallel.asynchronous.task.ParallelTask;
import org.uma.jmetal.problem.Problem;
import org.uma.jmetal.solution.Solution;
import org.uma.jmetal.util.ConstraintHandling;
import org.uma.jmetal.util.comparator.dominanceComparator.impl.DominanceWithConstraintsComparator;
import org.uma.jmetal.util.densityestimator.impl.CrowdingDistanceDensityEstimator;
import org.uma.jmetal.util.errorchecking.Check;
import org.uma.jmetal.util.legacy.qualityindicator.impl.hypervolume.Hypervolume;
import org.uma.jmetal.util.legacy.qualityindicator.impl.hypervolume.impl.PISAHypervolume;
import org.uma.jmetal.util.ranking.Ranking;
import org.uma.jmetal.util.ranking.impl.FastNonDominatedSortRanking;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Distributed steady-state SMS-EMOA (S-Metric Selection Evolutionary Multi-objective Algorithm).
 *
 * <p>SMS-EMOA differs from NSGA-II in its environmental selection criterion: rather than
 * using crowding distance to break ties within the last non-dominated front, it removes
 * the solution with the <em>smallest hypervolume contribution</em> to the joint population.
 * This promotes diversity in objective space without requiring a crowding-distance
 * approximation.
 *
 * <p>Selection procedure in {@link #processComputedTask} (steady-state variant):
 * <ol>
 *   <li>Discard the new offspring if the population already holds a solution with the same
 *       variables, as the other steady-state algorithms do (it still counts as an evaluation
 *       and enters the archive).</li>
 *   <li>Add the new offspring to the current population, forming a joint population of
 *       size {@code populationSize + 1}.</li>
 *   <li>Apply fast non-dominated sorting with the algorithm's dominance comparator, which
 *       takes constraints into account ({@link DominanceWithConstraintsComparator}), to
 *       identify all fronts.</li>
 *   <li>From the last (worst) front, compute each solution's hypervolume contribution.</li>
 *   <li>Remove the solution with the minimum hypervolume contribution from the last
 *       front, keeping the population size constant at {@code populationSize}.</li>
 * </ol>
 *
 * <p>The constructor decides how the contributions are measured:
 * <ul>
 *   <li>With an ideal and a reference point, in the fixed box between them
 *       ({@link HypervolumeSelection}): every objective weighs the same whatever its scale, the
 *       population does not move the box, and a solution beyond the reference point contributes
 *       minus its distance from the box, so the farthest goes first. {@code watch_front.py}
 *       measures the hypervolume of the traces in the same box when it gets the same points. This
 *       is how {@code algorithm = smsemoa} runs from a configuration file, and the points can
 *       change while the run goes on ({@link #reconfigure}). A value better than the ideal point
 *       is not clipped; the first feasible solution that has one is reported once per box.</li>
 *   <li>Without them, as up to jdisrest 1.3.0, with jMetal's PISA hypervolume: normalized by the
 *       extremes of the joint population, with the reference point 100 units beyond its maximum in
 *       each objective, so the contributions depend on the scale of the objectives and on the
 *       worst member of the joint population.</li>
 * </ul>
 *
 * <p>With PISA's hypervolume the contributions are undefined when an objective has the same value
 * in every member of the joint population: it normalizes by the range of each objective and
 * throws. In that case, when the last front has more than one member, the member of the last front
 * with the smallest crowding distance is removed instead, and a warning is logged once per run. A
 * fixed box needs no such fallback.
 *
 * <p>All other algorithm infrastructure (Spring Boot, task queues, archive, warm start,
 * trace saving) is inherited from {@link SteadyStateEvolutionaryAlgorithm}.
 *
 * <p>Since jdisrest 1.2 the ranking is constraint-aware and duplicates are filtered. Earlier
 * versions ranked with plain Pareto dominance (as jMetal's own SMS-EMOA does), so an infeasible
 * solution could push feasible ones out of the population; they also admitted exact duplicates,
 * and a constant objective ended the run with an exception.
 *
 * @param <S> the solution type (typically {@code IntegerSolution} or {@code CompositeSolution})
  * @author Jesús Galeano Brajones (Universidad de Extremadura)
 */
public class SMSEMOA<S extends Solution<?>> extends SteadyStateEvolutionaryAlgorithm<S> {

    /**
     * PISA's hypervolume, which measures the contributions of a master built without an ideal and
     * a reference point.
     */
    private final Hypervolume<S> hypervolume;

    /**
     * The box the contributions are measured in, or {@code null} to measure them with
     * {@link #hypervolume}. Read and replaced inside {@code synchronized (population)}.
     */
    private HypervolumeSelection box;

    /** Whether the constant-objective fallback has been reported (once per run). Algorithm thread only. */
    private boolean constantObjectiveReported;

    /**
     * Whether a feasible solution better than the ideal point has been reported, once per box.
     * Read and written inside {@code synchronized (population)}.
     */
    private boolean beyondIdealReported;

    /**
     * Constructs a distributed steady-state SMS-EMOA master that measures the contributions with
     * jMetal's PISA hypervolume, normalized by the extremes of the joint population (see the class
     * description). The constructor that takes an ideal and a reference point measures them in a
     * fixed box instead.
     *
     * @param host           hostname or IP address the REST server will advertise
     * @param port           HTTP port for the REST server
     * @param problem        the optimization problem (evaluation delegated to workers)
     * @param populationSize number of solutions maintained in the population
     * @param crossover      crossover operator applied during offspring generation
     * @param mutation       mutation operator applied to offspring
     * @param termination    stopping criterion (e.g., max evaluations)
     * @param tracesFolder   directory for periodic VAR/FUN trace files, or {@code null}
     *                       to disable trace output
     */
    public SMSEMOA(String host, int port, Problem<S> problem, int populationSize,
            CrossoverOperator<S> crossover, MutationOperator<S> mutation,
            Termination termination, String tracesFolder) {
        super(host, port, problem, populationSize, crossover, mutation,
              new NaryTournamentSelection<>(),
              new DominanceWithConstraintsComparator<>(),
              termination, tracesFolder);

        this.hypervolume = new PISAHypervolume<>();
    }

    /**
     * Constructs a distributed steady-state SMS-EMOA master that measures the contributions in the
     * fixed box between an ideal and a reference point ({@link HypervolumeSelection}).
     *
     * @param host           hostname or IP address the REST server will advertise
     * @param port           HTTP port for the REST server
     * @param problem        the optimization problem (evaluation delegated to workers)
     * @param populationSize number of solutions maintained in the population
     * @param crossover      crossover operator applied during offspring generation
     * @param mutation       mutation operator applied to offspring
     * @param termination    stopping criterion (e.g., max evaluations)
     * @param idealPoint     the best value of each objective of the problem, the origin of the box
     * @param referencePoint the worst value of each objective that still counts, greater than the
     *                       ideal point in every objective
     * @param tracesFolder   directory for periodic VAR/FUN trace files, or {@code null}
     *                       to disable trace output
     * @throws IllegalArgumentException if the points cannot make a box
     *                                  ({@link HypervolumeSelection#check}) or do not have one
     *                                  value per objective of the problem
     * @throws RuntimeException         (jMetal's {@code NullParameterException}) if
     *                                  {@code problem} is {@code null}; every check runs before
     *                                  the REST server starts
     */
    public SMSEMOA(String host, int port, Problem<S> problem, int populationSize,
            CrossoverOperator<S> crossover, MutationOperator<S> mutation, Termination termination,
            double[] idealPoint, double[] referencePoint, String tracesFolder) {
        // Checked before super(...), which starts the REST server: wrong points must not leave a
        // half-built master with a live server that keeps the JVM running.
        Check.notNull(problem, "problem");
        this.box = boxFor(idealPoint, referencePoint, problem.numberOfObjectives());

        super(host, port, problem, populationSize, crossover, mutation, new NaryTournamentSelection<>(),
                new DominanceWithConstraintsComparator<>(), termination, tracesFolder);

        this.hypervolume = new PISAHypervolume<>();
        Log.info("SMS-EMOA measures the hypervolume contributions in the box of " + box);
    }

    /**
     * The box of the points for a problem with {@code numberOfObjectives} objectives.
     *
     * @throws IllegalArgumentException if the points cannot make a box
     *                                  ({@link HypervolumeSelection#check}) or have another
     *                                  number of values
     */
    static HypervolumeSelection boxFor(double[] idealPoint, double[] referencePoint, int numberOfObjectives) {
        HypervolumeSelection box = new HypervolumeSelection(idealPoint, referencePoint);
        if (box.numberOfObjectives() != numberOfObjectives) {
            throw new IllegalArgumentException("the ideal and the reference point have " + box.numberOfObjectives()
                    + " values, but the problem has " + numberOfObjectives + " objectives");
        }
        return box;
    }

    /**
     * The box the hypervolume contributions are measured in now.
     *
     * @return the box, or {@code null} if PISA's hypervolume measures them (a master built without
     *         an ideal and a reference point, and not reconfigured with them)
     */
    public HypervolumeSelection hypervolumeBox() {
        synchronized (population) {
            return box;
        }
    }

    /**
     * Replaces the SMS-EMOA settings that can change while the run goes on: the variation
     * operators and the box the contributions are measured in. The population size stays as it
     * is. Every argument is checked before anything changes, so a wrong value leaves the run as it
     * was. The new box applies from the next replacement on; a master built without points
     * measures in it from then on.
     *
     * @param crossover      the new crossover operator
     * @param mutation       the new mutation operator
     * @param idealPoint     the new ideal point
     * @param referencePoint the new reference point
     * @throws IllegalArgumentException if the points cannot make a box
     *                                  ({@link HypervolumeSelection#check}) or do not have one
     *                                  value per objective of the problem
     * @throws RuntimeException         (jMetal's {@code NullParameterException}) if an operator
     *                                  is {@code null}
     */
    public void reconfigure(CrossoverOperator<S> crossover, MutationOperator<S> mutation, double[] idealPoint,
            double[] referencePoint) {
        Check.notNull(crossover, "crossover");
        Check.notNull(mutation, "mutation");
        HypervolumeSelection next = boxFor(idealPoint, referencePoint, problem.numberOfObjectives());
        // Task creation and result processing read these settings under the same lock.
        synchronized (population) {
            setVariation(crossover, mutation);
            if (!next.equals(box)) {
                box = next;
                beyondIdealReported = false;
            }
        }
    }

    /**
     * Integrates an evaluated offspring into the population using SMS-EMOA selection.
     *
     * <p>A copy of the offspring enters the archive. If the population already holds a solution
     * with the same variables, the offspring goes no further. If the population has not yet
     * reached {@code populationSize}, the offspring is added directly. Otherwise
     * the SMS-EMOA replacement removes one member of the joint population (current + offspring),
     * maintaining exactly {@code populationSize} solutions.
     *
     * @param task the completed task whose solution has been evaluated by a worker
     */
    @Override
    @SuppressWarnings("unchecked")
    public void processComputedTask(ParallelTask<S> task) {
        evaluations++;
        S sol = (S) task.getContents().copy();
        archive.add((S) sol.copy());  // never share an instance with the population

        synchronized (population) {
            if (box != null && !beyondIdealReported && ConstraintHandling.isFeasible(sol)) {
                String warning = beyondIdeal(box, sol.objectives());
                if (warning != null) {
                    beyondIdealReported = true;
                    Log.warn(warning);
                }
            }
            if (solutionInThePopulation(sol)) {
                return;  // exact duplicate of a member: counted and archived, not inserted
            }
            if (population.size() < populationSize) {
                // Population not yet full — add directly without selection pressure.
                population.add(sol);
                populationSignatures.add(solutionKey(sol));
            } else {
                List<S> jointPopulation = new ArrayList<>(population);
                jointPopulation.add(sol);

                List<S> resultPopulation;
                if (box != null) {
                    resultPopulation = survivors(jointPopulation, dominanceComparator, box);
                } else {
                    int constant = constantObjective(jointPopulation);
                    if (constant >= 0 && !constantObjectiveReported) {
                        constantObjectiveReported = true;
                        Log.warn("SMS-EMOA: objective " + constant + " has the same value in the whole population"
                                + " — removing the most crowded member of the last front instead of the smallest"
                                + " hypervolume contribution while that lasts (reported once)");
                    }
                    resultPopulation = survivors(jointPopulation, dominanceComparator, hypervolume);
                }

                population.clear();
                population.addAll(resultPopulation);
                rebuildPopulationSignatures();
            }
        }
    }

    /**
     * The warning for a feasible solution with these objectives when one of them is better than
     * the ideal point of the box.
     *
     * @param box        the box the contributions are measured in
     * @param objectives the objectives of the solution
     * @return the warning, or {@code null} if no objective is better than the ideal point
     */
    static String beyondIdeal(HypervolumeSelection box, double[] objectives) {
        int objective = box.objectiveBeyondIdeal(objectives);
        return objective < 0 ? null : "SMS-EMOA: a feasible solution, " + Arrays.toString(objectives)
                + ", is better than the ideal point " + Arrays.toString(box.idealPoint()) + " in objective "
                + objective + ". Values beyond the ideal point are not clipped: they enlarge the hypervolume of"
                + " their solution. A lower ideal point keeps the front inside the box (reported once per box)";
    }

    // ── Environmental selection ───────────────────────────────────────────────

    /**
     * The SMS-EMOA replacement with PISA's hypervolume: the joint population without its least
     * valuable member.
     *
     * <p>The joint population is ranked with {@code dominanceComparator}. Every front but the last
     * survives whole. From the last front the member with the smallest hypervolume contribution,
     * computed against the whole joint population, is removed; when the last front has a single
     * member, that member is removed. When the last front has several members and some objective
     * is constant over the joint population ({@link #constantObjective}), so that the
     * contributions are undefined, the member of the last front with the smallest crowding
     * distance is removed instead (on a tie, the one ranked last).
     *
     * <p>Writes rank, hypervolume-contribution or crowding attributes into the members, so the
     * caller must hold whatever lock guards them.
     *
     * @param jointPopulation     the population plus the new solution; not modified
     * @param dominanceComparator the dominance used to rank
     * @param hypervolume         the hypervolume used for the contributions
     * @param <S>                 the solution type
     * @return a new list with every member of {@code jointPopulation} but one
     */
    static <S extends Solution<?>> List<S> survivors(List<S> jointPopulation, Comparator<S> dominanceComparator,
            Hypervolume<S> hypervolume) {
        return rankedSurvivors(jointPopulation, dominanceComparator, lastFront -> {
            List<S> sorted = lastFront;
            if (lastFront.size() > 1 && constantObjective(jointPopulation) >= 0) {
                CrowdingDistanceDensityEstimator<S> crowding = new CrowdingDistanceDensityEstimator<>();
                crowding.compute(lastFront);
                lastFront.sort(crowding.comparator());  // decreasing distance: the most crowded last
            } else {
                // Sorted by decreasing contribution, so the smallest is last; a single member stays as is.
                sorted = hypervolume.computeHypervolumeContribution(lastFront, jointPopulation);
            }
            return sorted.subList(0, sorted.size() - 1);
        });
    }

    /**
     * The SMS-EMOA replacement in a fixed box: the joint population without the member of its
     * last front with the smallest contribution ({@link HypervolumeSelection#leastContributor},
     * the last of them on a tie), which is its only member when it has one. The others keep their
     * order. Ranked as with PISA's hypervolume; a constant objective needs no fallback.
     *
     * <p>Writes rank attributes into the members, so the caller must hold whatever lock guards
     * them.
     *
     * @param jointPopulation     the population plus the new solution; not modified
     * @param dominanceComparator the dominance used to rank
     * @param box                 the box the contributions are measured in
     * @param <S>                 the solution type
     * @return a new list with every member of {@code jointPopulation} but one
     */
    static <S extends Solution<?>> List<S> survivors(List<S> jointPopulation, Comparator<S> dominanceComparator,
            HypervolumeSelection box) {
        return rankedSurvivors(jointPopulation, dominanceComparator, lastFront -> {
            lastFront.remove(box.leastContributor(lastFront.stream().map(Solution::objectives).toList()));
            return lastFront;
        });
    }

    /**
     * Ranks the joint population with {@code dominanceComparator}: every front but the last
     * survives whole, followed by what {@code keep} keeps of a copy of the last front.
     */
    private static <S extends Solution<?>> List<S> rankedSurvivors(List<S> jointPopulation,
            Comparator<S> dominanceComparator, UnaryOperator<List<S>> keep) {
        Ranking<S> ranking = new FastNonDominatedSortRanking<>(dominanceComparator);
        ranking.compute(jointPopulation);
        int lastFrontIndex = ranking.getNumberOfSubFronts() - 1;

        List<S> resultPopulation = new ArrayList<>(jointPopulation.size() - 1);
        for (int i = 0; i < lastFrontIndex; i++) {
            resultPopulation.addAll(ranking.getSubFront(i));
        }
        resultPopulation.addAll(keep.apply(new ArrayList<>(ranking.getSubFront(lastFrontIndex))));
        return resultPopulation;
    }

    /**
     * The first objective whose value is the same in every solution, or {@code -1} if there is
     * none (or the list is empty). Values are compared with {@code ==}, as the hypervolume
     * compares the minimum and maximum of each objective.
     *
     * @param solutions the solutions to examine
     * @return the index of a constant objective, or {@code -1}
     */
    static int constantObjective(List<? extends Solution<?>> solutions) {
        if (solutions.isEmpty()) {
            return -1;
        }
        double[] first = solutions.getFirst().objectives();
        for (int i = 0; i < first.length; i++) {
            boolean constant = true;
            for (Solution<?> s : solutions) {
                if (s.objectives()[i] != first[i]) {
                    constant = false;
                    break;
                }
            }
            if (constant) {
                return i;
            }
        }
        return -1;
    }
}
