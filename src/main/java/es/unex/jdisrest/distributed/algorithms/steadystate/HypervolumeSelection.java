package es.unex.jdisrest.distributed.algorithms.steadystate;

import org.uma.jmetal.qualityindicator.impl.hypervolume.HypervolumeContribution2D;
import org.uma.jmetal.qualityindicator.impl.hypervolume.impl.WFGHypervolume;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The hypervolume contributions by which {@link SMSEMOA} discards a solution, measured in a fixed
 * box between an ideal point and a reference point instead of between the extremes of the
 * population, so that the run optimizes the same hypervolume whatever its population holds. The
 * hypervolume of a set in the same box ({@link #hypervolume}) measures how far a run has got:
 * {@link es.unex.jdisrest.distributed.HypervolumeStagnation} watches it grow.
 *
 * <p>Each objective is normalized as {@code (f - ideal) / (reference - ideal)}: the ideal point
 * becomes the origin and the reference point (1, ..., 1), so every objective weighs the same
 * whatever its scale. A solution counts if it is better than the reference point in every
 * objective. A value better than the ideal point is not clipped: it stays below 0 and enlarges the
 * hypervolume of its solution. A solution that does not count has no hypervolume, and its
 * contribution is minus its distance beyond the reference point, the sum of how far each
 * normalized objective exceeds 1, so the farthest is discarded first; an objective that is not a
 * number, or is infinite once normalized, puts it infinitely far. One on the boundary of the box
 * gets 0.
 *
 * <p>The exclusive contributions of the solutions that count come from jMetal: its
 * {@code HypervolumeContribution2D} for two objectives and its {@link WFGHypervolume} for more,
 * which keeps its working state in static fields, so that calculation is serialized on this
 * class; so is the hypervolume of a set of two objectives or more, which is the WFG one. With one
 * objective, the best solution contributes the gap to the next value, or to the reference point
 * when it is alone, unless another solution shares its value, and the hypervolume of a set is
 * the gap between its best value and the reference point.
 *
 * <p>Instances are immutable: a running {@link SMSEMOA} replaces its box with another.
 */
public final class HypervolumeSelection {

    private final double[] idealPoint;
    private final double[] referencePoint;
    private final double[] range;

    /**
     * @param idealPoint     the best value of each objective, the origin of the box
     * @param referencePoint the worst value of each objective that still counts, greater than the
     *                       ideal point in every objective
     * @throws IllegalArgumentException if the points cannot make a box (see {@link #check})
     */
    public HypervolumeSelection(double[] idealPoint, double[] referencePoint) {
        String reason = check(idealPoint, referencePoint);
        if (reason != null) {
            throw new IllegalArgumentException(reason);
        }
        this.idealPoint = idealPoint.clone();
        this.referencePoint = referencePoint.clone();
        this.range = new double[idealPoint.length];
        for (int i = 0; i < range.length; i++) {
            range[i] = referencePoint[i] - idealPoint[i];
        }
    }

    /**
     * Why two points cannot make a box, without building it.
     *
     * @param idealPoint     the best value of each objective
     * @param referencePoint the worst value of each objective that still counts
     * @return {@code null} if both have the same number of values, at least one, every value is
     *         finite and the reference point is greater than the ideal point in every objective by
     *         a finite amount; otherwise the reason
     */
    public static String check(double[] idealPoint, double[] referencePoint) {
        if (idealPoint == null || referencePoint == null) {
            return "the ideal and the reference point are required";
        }
        if (idealPoint.length == 0 || idealPoint.length != referencePoint.length) {
            return "the ideal and the reference point need one value per objective, as many in both, got "
                    + idealPoint.length + " and " + referencePoint.length;
        }
        for (int i = 0; i < idealPoint.length; i++) {
            if (!Double.isFinite(idealPoint[i]) || !Double.isFinite(referencePoint[i])) {
                return "the ideal and the reference point must be finite, got " + Arrays.toString(idealPoint)
                        + " and " + Arrays.toString(referencePoint);
            }
        }
        for (int i = 0; i < idealPoint.length; i++) {
            if (!(referencePoint[i] > idealPoint[i])) {
                return "the reference point must be greater than the ideal point in every objective, got "
                        + Arrays.toString(idealPoint) + " and " + Arrays.toString(referencePoint);
            }
            if (Double.isInfinite(referencePoint[i] - idealPoint[i])) {
                return "the box between the ideal and the reference point is too large to measure in objective "
                        + i + ", got " + Arrays.toString(idealPoint) + " and " + Arrays.toString(referencePoint);
            }
        }
        return null;
    }

    /**
     * The number of objectives of the box.
     *
     * @return the number of values of each point
     */
    public int numberOfObjectives() {
        return idealPoint.length;
    }

    /**
     * The ideal point of the box.
     *
     * @return a copy of it
     */
    public double[] idealPoint() {
        return idealPoint.clone();
    }

    /**
     * The reference point of the box.
     *
     * @return a copy of it
     */
    public double[] referencePoint() {
        return referencePoint.clone();
    }

    /**
     * The contribution of each solution to the hypervolume of the set, what the set loses without
     * it, in the normalized box; for a solution that does not count, minus its distance beyond the
     * reference point (see the class description).
     *
     * @param objectives the objectives of each solution
     * @return the contributions, in the order of {@code objectives}
     * @throws IllegalArgumentException if a solution has another number of objectives
     */
    public double[] contributions(List<double[]> objectives) {
        double[] contributions = new double[objectives.size()];
        int[] counting = new int[objectives.size()];
        double[][] inside = new double[objectives.size()][];
        int count = 0;
        for (int i = 0; i < objectives.size(); i++) {
            double[] normalized = normalize(objectives.get(i));
            double excess = 0.0;
            boolean counts = true;
            for (double value : normalized) {
                excess += Math.max(0.0, value - 1.0);
                counts &= value < 1.0;
            }
            if (counts) {
                counting[count] = i;
                inside[count++] = normalized;
            } else {
                contributions[i] = 0.0 - excess;  // 0.0, not -0.0, on the boundary
            }
        }
        double[] exclusive = exclusiveContributions(Arrays.copyOf(inside, count));
        for (int j = 0; j < count; j++) {
            contributions[counting[j]] = exclusive[j];
        }
        return contributions;
    }

    /**
     * The hypervolume of a set of solutions in the normalized box: the volume of the part of the
     * box that they dominate, 1 for a solution on the ideal point. The solutions that do not count
     * add nothing, and a value better than the ideal point enlarges the volume, as it enlarges a
     * contribution (see the class description).
     *
     * @param objectives the objectives of each solution
     * @return the hypervolume, 0 if no solution counts
     * @throws IllegalArgumentException if a solution has another number of objectives
     */
    public double hypervolume(List<double[]> objectives) {
        List<double[]> inside = new ArrayList<>();
        for (double[] solution : objectives) {
            double[] normalized = normalize(solution);
            boolean counts = true;
            for (double value : normalized) {
                counts &= value < 1.0;
            }
            if (counts) {
                inside.add(normalized);
            }
        }
        if (inside.isEmpty()) {
            return 0.0;
        }
        if (idealPoint.length == 1) {
            double best = 1.0;
            for (double[] point : inside) {
                best = Math.min(best, point[0]);
            }
            return 1.0 - best;
        }
        double[] reference = new double[idealPoint.length];
        Arrays.fill(reference, 1.0);
        synchronized (HypervolumeSelection.class) {
            return new WFGHypervolume(reference).compute(inside.toArray(double[][]::new));
        }
    }

    /**
     * The solution to discard: the one with the smallest contribution, the last of them on a tie.
     *
     * @param objectives the objectives of each solution
     * @return its index in {@code objectives}
     * @throws IllegalArgumentException if there is no solution, or one has another number of
     *                                  objectives
     */
    public int leastContributor(List<double[]> objectives) {
        if (objectives.isEmpty()) {
            throw new IllegalArgumentException("there is no solution to choose from");
        }
        double[] contributions = contributions(objectives);
        int least = 0;
        for (int i = 1; i < contributions.length; i++) {
            if (contributions[i] <= contributions[least]) {
                least = i;
            }
        }
        return least;
    }

    /**
     * The first objective in which a solution is better than the ideal point.
     *
     * @param objectives the objectives of the solution
     * @return the index of that objective, or {@code -1} if there is none
     */
    public int objectiveBeyondIdeal(double[] objectives) {
        for (int i = 0; i < Math.min(objectives.length, idealPoint.length); i++) {
            if (objectives[i] < idealPoint[i]) {
                return i;
            }
        }
        return -1;
    }

    /** Two boxes are equal when they have the same ideal point and the same reference point. */
    @Override
    public boolean equals(Object other) {
        return other instanceof HypervolumeSelection box && Arrays.equals(idealPoint, box.idealPoint)
                && Arrays.equals(referencePoint, box.referencePoint);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(idealPoint) + Arrays.hashCode(referencePoint);
    }

    /** The box as the logs show it: {@code ideal point [0.0, 0.0], reference point [1.0, 2.0]}. */
    @Override
    public String toString() {
        return "ideal point " + Arrays.toString(idealPoint) + ", reference point " + Arrays.toString(referencePoint);
    }

    private double[] normalize(double[] objectives) {
        if (objectives.length != idealPoint.length) {
            throw new IllegalArgumentException("the box has " + idealPoint.length + " objectives, but a solution has "
                    + objectives.length);
        }
        double[] normalized = new double[objectives.length];
        for (int i = 0; i < objectives.length; i++) {
            double value = (objectives[i] - idealPoint[i]) / range[i];
            normalized[i] = Double.isFinite(value) ? value : Double.POSITIVE_INFINITY;  // a failed evaluation
        }
        return normalized;
    }

    /** The exclusive contributions of normalized points that are all better than (1, ..., 1). */
    private double[] exclusiveContributions(double[][] front) {
        if (front.length == 0) {
            return new double[0];
        }
        double[] reference = new double[idealPoint.length];
        Arrays.fill(reference, 1.0);
        if (reference.length == 1) {
            return oneObjective(front);
        }
        if (reference.length == 2) {
            return HypervolumeContribution2D.compute(front, reference);
        }
        synchronized (HypervolumeSelection.class) {
            return new WFGHypervolume(reference).computeHypervolumeContribution(front);
        }
    }

    /** One objective: only a best value that no other point shares contributes, up to the next value or 1. */
    private static double[] oneObjective(double[][] front) {
        double[] contributions = new double[front.length];
        int best = 0;
        for (int i = 1; i < front.length; i++) {
            if (front[i][0] < front[best][0]) {
                best = i;
            }
        }
        double next = 1.0;
        for (int i = 0; i < front.length; i++) {
            if (i != best) {
                if (front[i][0] == front[best][0]) {
                    return contributions;
                }
                next = Math.min(next, front[i][0]);
            }
        }
        contributions[best] = next - front[best][0];
        return contributions;
    }
}
