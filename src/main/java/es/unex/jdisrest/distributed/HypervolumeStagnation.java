package es.unex.jdisrest.distributed;

import es.unex.jdisrest.distributed.algorithms.steadystate.HypervolumeSelection;
import org.uma.jmetal.solution.Solution;
import org.uma.jmetal.util.ConstraintHandling;

import java.util.ArrayList;
import java.util.List;

/**
 * A stopping criterion of a steady-state run: the hypervolume of the front of its results has
 * stopped growing. The front holds the objectives of the feasible results that no other result of
 * the run equals or betters in every objective, and its hypervolume is measured in the box of an
 * ideal and a reference point, normalized as {@link HypervolumeSelection#hypervolume} does: 0
 * while no result is better than the reference point in every objective, 1 for a result on the
 * ideal point. The run stagnates once {@code evaluations} results in a row have not raised that
 * hypervolume by more than {@code minImprovement} over its value when the count started: at the
 * start, at the last improvement or at the last change of the settings. With a
 * {@code minImprovement} of 0, any growth is an improvement, however small; with more, a slow
 * growth counts once it adds up to more than that.
 *
 * <p>Every result counts, also an infeasible one or one with an objective that is not a number,
 * which add nothing to the front. Once stagnant, the criterion stays so, even if a later result
 * raises the hypervolume: the run is ending, and the results still in flight must not start it
 * again.
 *
 * <p>The front keeps the results beyond the reference point too, so that {@link #reconfigure}
 * can measure it in another box; the count then starts again from the hypervolume of the front
 * in the new box. The hypervolume is computed again whenever a result joins the front, on the
 * thread that records it.
 *
 * <p>{@link SteadyStateEvolutionaryAlgorithm#setStagnation} records in it every result the
 * algorithm processes, and ends the run once it is stagnant; the configuration files set one
 * with the {@code stagnation.*} keys. The methods are thread-safe.
 */
public final class HypervolumeStagnation {

    /**
     * The objectives of the feasible results that no other result equals or betters in every
     * objective.
     */
    private final List<double[]> front = new ArrayList<>();
    private int evaluations;
    private HypervolumeSelection box;
    private double minImprovement;
    private int results;
    private double hypervolume;
    /** The hypervolume when the count started: at the start, the last improvement or change. */
    private double counted;
    /** The results recorded when the count started. */
    private int countStart;
    private volatile boolean stagnant;

    /**
     * A criterion with an empty front.
     *
     * @param evaluations    results without an improvement after which the run stagnates, at
     *                       least 1
     * @param idealPoint     the best value of each objective, the origin of the box
     * @param referencePoint the worst value of each objective that still counts, greater than the
     *                       ideal point in every objective
     * @param minImprovement the growth of the hypervolume that an improvement exceeds, a number
     *                       of at least 0
     * @throws IllegalArgumentException if a value is out of its range or the points cannot make a
     *                                  box (see {@link HypervolumeSelection#check})
     */
    public HypervolumeStagnation(int evaluations, double[] idealPoint, double[] referencePoint, double minImprovement) {
        this.box = settings(evaluations, idealPoint, referencePoint, minImprovement);
        this.evaluations = evaluations;
        this.minImprovement = minImprovement;
    }

    /** The box of the settings, once they are checked. */
    private static HypervolumeSelection settings(int evaluations, double[] idealPoint, double[] referencePoint,
            double minImprovement) {
        if (evaluations < 1) {
            throw new IllegalArgumentException("evaluations must be at least 1, got " + evaluations);
        }
        if (!(minImprovement >= 0.0) || Double.isInfinite(minImprovement)) {
            throw new IllegalArgumentException("minImprovement must be a number of at least 0, got " + minImprovement);
        }
        return new HypervolumeSelection(idealPoint, referencePoint);
    }

    /**
     * Records a result: it joins the front if it is feasible, its objectives are numbers and no
     * result of the front equals or betters it in every objective, and the results it betters
     * leave the front.
     *
     * @param result an evaluated solution of the run
     * @return whether the hypervolume grew by more than {@code minImprovement}, which starts the
     *         count again
     * @throws IllegalArgumentException if the result has another number of objectives than the
     *                                  box; it is not recorded then
     */
    public synchronized boolean record(Solution<?> result) {
        double[] objectives = result.objectives();
        if (objectives.length != box.numberOfObjectives()) {
            throw new IllegalArgumentException("the box has " + box.numberOfObjectives()
                    + " objectives, but a result has " + objectives.length);
        }
        results++;
        boolean improved = false;
        if (ConstraintHandling.isFeasible(result) && finite(objectives) && join(objectives)) {
            hypervolume = box.hypervolume(front);
            if (hypervolume > counted + minImprovement) {
                counted = hypervolume;
                countStart = results;
                improved = true;
            }
        }
        if (results - countStart >= evaluations) {
            stagnant = true;
        }
        return improved;
    }

    /**
     * Changes the settings: the front is measured in the new box, and the count starts again from
     * its hypervolume there. A criterion that is stagnant stays so.
     *
     * @param evaluations    results without an improvement after which the run stagnates, at
     *                       least 1
     * @param idealPoint     the best value of each objective, the origin of the box
     * @param referencePoint the worst value of each objective that still counts
     * @param minImprovement the growth of the hypervolume that an improvement exceeds, at least 0
     * @throws IllegalArgumentException if a value is out of its range, the points cannot make a
     *                                  box or have another number of objectives; nothing changes
     *                                  then
     */
    public synchronized void reconfigure(int evaluations, double[] idealPoint, double[] referencePoint,
            double minImprovement) {
        HypervolumeSelection next = settings(evaluations, idealPoint, referencePoint, minImprovement);
        if (next.numberOfObjectives() != box.numberOfObjectives()) {
            throw new IllegalArgumentException("the box has " + box.numberOfObjectives()
                    + " objectives, the new points " + next.numberOfObjectives());
        }
        this.box = next;
        this.evaluations = evaluations;
        this.minImprovement = minImprovement;
        hypervolume = box.hypervolume(front);
        counted = hypervolume;
        countStart = results;
    }

    /**
     * Whether {@code evaluations} results in a row have not improved the hypervolume. Once it is,
     * it stays so.
     *
     * @return whether the criterion is met
     */
    public boolean isStagnant() {
        return stagnant;
    }

    /**
     * The results without an improvement after which the run stagnates.
     *
     * @return at least 1
     */
    public synchronized int evaluations() {
        return evaluations;
    }

    /**
     * The growth of the hypervolume that an improvement exceeds.
     *
     * @return at least 0
     */
    public synchronized double minImprovement() {
        return minImprovement;
    }

    /**
     * The box in which the hypervolume is measured.
     *
     * @return its ideal and reference points
     */
    public synchronized HypervolumeSelection box() {
        return box;
    }

    /**
     * The hypervolume of the front in the box.
     *
     * @return 0 before any result better than the reference point in every objective
     */
    public synchronized double hypervolume() {
        return hypervolume;
    }

    /**
     * The results recorded so far.
     *
     * @return their number
     */
    public synchronized int results() {
        return results;
    }

    /**
     * The results recorded since the count started: at the start, the last improvement or the
     * last change of the settings.
     *
     * @return their number
     */
    public synchronized int withoutImprovement() {
        return results - countStart;
    }

    /**
     * The results on the front.
     *
     * @return their number
     */
    public synchronized int frontSize() {
        return front.size();
    }

    /**
     * The settings as the logs show them.
     *
     * @return for instance {@code no growth of the hypervolume over 0.0 in 3000 evaluations, in
     *         the box of ideal point [0.0, 0.0], reference point [1.0, 2.0]}
     */
    public synchronized String describe() {
        return "no growth of the hypervolume over " + minImprovement + " in " + evaluations
                + " evaluations, in the box of " + box;
    }

    private static boolean finite(double[] objectives) {
        for (double value : objectives) {
            if (!Double.isFinite(value)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Adds the objectives to the front unless a result of the front equals or betters them in
     * every objective, and removes the results they equal or better.
     *
     * @return whether they joined the front
     */
    private boolean join(double[] objectives) {
        for (double[] member : front) {
            if (weaklyDominates(member, objectives)) {
                return false;
            }
        }
        front.removeIf(member -> weaklyDominates(objectives, member));
        front.add(objectives.clone());
        return true;
    }

    private static boolean weaklyDominates(double[] first, double[] second) {
        for (int i = 0; i < first.length; i++) {
            if (first[i] > second[i]) {
                return false;
            }
        }
        return true;
    }
}
