package es.unex.jdisrest.distributed.algorithms.steadystate;

import es.unex.jdisrest.distributed.SteadyStateMaster;
import org.junit.jupiter.api.Test;
import org.uma.jmetal.component.catalogue.common.termination.impl.TerminationByEvaluations;
import org.uma.jmetal.operator.crossover.impl.SBXCrossover;
import org.uma.jmetal.operator.mutation.impl.PolynomialMutation;
import org.uma.jmetal.problem.multiobjective.zdt.ZDT1;
import org.uma.jmetal.solution.doublesolution.DoubleSolution;
import org.uma.jmetal.solution.doublesolution.impl.DefaultDoubleSolution;
import org.uma.jmetal.util.bounds.Bounds;
import org.uma.jmetal.util.comparator.dominanceComparator.impl.DominanceWithConstraintsComparator;
import org.uma.jmetal.util.errorchecking.JMetalException;
import org.uma.jmetal.util.legacy.qualityindicator.impl.hypervolume.impl.PISAHypervolume;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The SMS-EMOA replacement ({@link SMSEMOA#survivors}): the smallest hypervolume contribution of
 * the last front leaves, ranking takes constraints into account, and an objective that is
 * constant over the joint population (where the hypervolume throws) falls back to crowding
 * distance instead of ending the run. In a fixed box ({@link HypervolumeSelection}) a solution
 * beyond the reference point leaves first and a constant objective needs no fallback; points that
 * make no box for the problem fail before the REST server starts.
 */
class SMSEMOATest {

    private static final DominanceWithConstraintsComparator<DoubleSolution> DOMINANCE =
            new DominanceWithConstraintsComparator<>();

    // ── Fixtures ──────────────────────────────────────────────────────────────

    /** A feasible solution whose objectives are {@code f} (its first variable numbers it). */
    static DoubleSolution solution(double... f) {
        return constrained(0.0, f);
    }

    /** A solution with one constraint of value {@code constraint} (negative = violated). */
    static DoubleSolution constrained(double constraint, double... f) {
        DoubleSolution s = new DefaultDoubleSolution(Collections.nCopies(1, Bounds.create(-100.0, 100.0)), f.length, 1);
        s.variables().set(0, f[0]);
        System.arraycopy(f, 0, s.objectives(), 0, f.length);
        s.constraints()[0] = constraint;
        return s;
    }

    static List<DoubleSolution> survivors(List<DoubleSolution> joint) {
        return SMSEMOA.survivors(joint, DOMINANCE, new PISAHypervolume<>());
    }

    static List<DoubleSolution> survivors(List<DoubleSolution> joint, double[] ideal, double[] reference) {
        return SMSEMOA.survivors(joint, DOMINANCE, new HypervolumeSelection(ideal, reference));
    }

    static double[] point(double... values) {
        return values;
    }

    /** Asserts that {@code survivors} is {@code joint} without exactly {@code dropped} (by identity). */
    static void assertDropped(DoubleSolution dropped, List<DoubleSolution> joint, List<DoubleSolution> survivors) {
        assertEquals(joint.size() - 1, survivors.size(), "exactly one member must leave");
        for (DoubleSolution s : joint) {
            boolean kept = survivors.stream().anyMatch(t -> t == s);
            assertEquals(s != dropped, kept, "only the expected member may leave: " + List.of(s.objectives()[0]));
        }
    }

    // ── survivors ─────────────────────────────────────────────────────────────

    @Test
    void smallestHypervolumeContributionOfTheLastFrontLeaves() {
        // One front; the inner contributions are 0.2*0.05 = 0.01 for b and 0.75*0.05 = 0.0375 for c.
        DoubleSolution a = solution(0.0, 1.0);
        DoubleSolution b = solution(0.2, 0.8);
        DoubleSolution c = solution(0.25, 0.75);
        DoubleSolution d = solution(1.0, 0.0);
        List<DoubleSolution> joint = List.of(a, b, c, d);

        assertDropped(b, joint, survivors(new ArrayList<>(joint)));
    }

    @Test
    void dominatedSingleMemberOfTheLastFrontLeaves() {
        DoubleSolution dominated = solution(2.0, 2.0);
        List<DoubleSolution> joint = List.of(solution(0.0, 1.0), solution(1.0, 0.0), dominated);

        assertDropped(dominated, joint, survivors(new ArrayList<>(joint)));
    }

    @Test
    void infeasibleSolutionWithBetterObjectivesIsRankedLastAndLeaves() {
        DoubleSolution infeasible = constrained(-1.0, 0.1, 0.1);
        List<DoubleSolution> joint = List.of(solution(0.0, 1.0), solution(0.5, 0.5), solution(1.0, 0.0), infeasible);

        assertDropped(infeasible, joint, survivors(new ArrayList<>(joint)));
    }

    @Test
    void constantObjectiveFallsBackToTheMostCrowdedMemberOfTheLastFront() {
        // A single front with the third objective constant. Crowding over the other two: the
        // extremes are infinite, (1,3) and (2.1,1.9) get 1.0, and (2,2) gets 0.55.
        DoubleSolution crowded = solution(2.0, 2.0, 1.0);
        List<DoubleSolution> joint = List.of(solution(0.0, 4.0, 1.0), solution(1.0, 3.0, 1.0), crowded,
                solution(2.1, 1.9, 1.0), solution(4.0, 0.0, 1.0));
        assertThrows(JMetalException.class,
                () -> new PISAHypervolume<DoubleSolution>().computeHypervolumeContribution(new ArrayList<>(joint), joint),
                "precondition: the hypervolume cannot rank this front");

        assertDropped(crowded, joint, survivors(new ArrayList<>(joint)));
    }

    @Test
    void constantObjectiveWithASingleMemberLastFrontDropsThatMember() {
        // With the second objective constant, the fronts are single solutions ordered by the first.
        DoubleSolution worst = solution(2.0, 1.0);
        List<DoubleSolution> joint = List.of(solution(0.0, 1.0), solution(1.0, 1.0), worst);

        assertDropped(worst, joint, survivors(new ArrayList<>(joint)));
    }

    @Test
    void jointPopulationIsLeftUntouched() {
        List<DoubleSolution> joint = new ArrayList<>(List.of(solution(0.0, 1.0), solution(0.5, 0.5), solution(1.0, 0.0)));
        List<DoubleSolution> before = new ArrayList<>(joint);

        survivors(joint);

        assertEquals(before, joint, "the caller's list must keep its members and order");
    }

    // ── survivors in a fixed box ──────────────────────────────────────────────

    @Test
    void theSmallestContributionInTheBoxLeavesAndTheOthersKeepTheirOrder() {
        // In the box (0, 0)-(1, 1) the contributions are 0.3 * 0.1, 0.05 * 0.4, 0.55 * 0.05 and
        // 0.1 * 0.45: b contributes least.
        DoubleSolution a = solution(0.0, 0.9);
        DoubleSolution b = solution(0.3, 0.5);
        DoubleSolution c = solution(0.35, 0.45);
        DoubleSolution d = solution(0.9, 0.0);
        List<DoubleSolution> joint = List.of(a, b, c, d);

        List<DoubleSolution> survivors = survivors(new ArrayList<>(joint), point(0, 0), point(1, 1));

        assertDropped(b, joint, survivors);
        assertEquals(List.of(a, c, d), survivors, "the order of the front");
    }

    @Test
    void theScaleOfEachObjectiveDoesNotMatterInTheBox() {
        // The second objective a thousand times larger: the same choice as in the unit box.
        DoubleSolution b = solution(0.3, 500);
        List<DoubleSolution> joint = List.of(solution(0.0, 900), b, solution(0.35, 450), solution(0.9, 0));

        assertDropped(b, joint, survivors(new ArrayList<>(joint), point(0, 0), point(1, 1000)));
    }

    @Test
    void aSolutionBeyondTheReferencePointLeavesFirstThoughPisaWouldKeepIt() {
        // e is the best in the second objective, so it is an extreme of the front, which PISA's
        // reference point 100 units beyond keeps; in the box it lies beyond the reference point.
        DoubleSolution e = solution(3.0, 0.0);
        List<DoubleSolution> joint = List.of(solution(0.0, 0.9), solution(0.5, 0.5), solution(0.9, 0.05), e);

        assertAll(
                () -> assertDropped(e, joint, survivors(new ArrayList<>(joint), point(0, 0), point(1, 1))),
                () -> assertTrue(survivors(new ArrayList<>(joint)).contains(e), "PISA keeps the extreme"));
    }

    @Test
    void theBoxRanksWithConstraintsAsPisaDoes() {
        DoubleSolution infeasible = constrained(-1.0, 0.1, 0.1);
        DoubleSolution dominated = solution(2.0, 2.0);
        List<DoubleSolution> withInfeasible = List.of(solution(0.0, 1.0), solution(0.5, 0.5), solution(1.0, 0.0),
                infeasible);
        List<DoubleSolution> withDominated = List.of(solution(0.0, 1.0), solution(1.0, 0.0), dominated);

        assertAll(
                () -> assertDropped(infeasible, withInfeasible,
                        survivors(new ArrayList<>(withInfeasible), point(0, 0), point(2, 2))),
                () -> assertDropped(dominated, withDominated,
                        survivors(new ArrayList<>(withDominated), point(0, 0), point(3, 3))));
    }

    @Test
    void aConstantObjectiveNeedsNoFallbackInTheBox() {
        // The third objective is constant; the box measures the others, where (2, 2) contributes
        // least, 0.02 * 0.2 of the normalized area against at least 0.0076 for the others.
        DoubleSolution least = solution(2.0, 2.0, 1.0);
        List<DoubleSolution> joint = List.of(solution(0.0, 4.0, 1.0), solution(1.0, 3.0, 1.0), least,
                solution(2.1, 1.9, 1.0), solution(4.0, 0.0, 1.0));

        assertDropped(least, joint, survivors(new ArrayList<>(joint), point(0, 0, 0), point(5, 5, 2)));
    }

    @Test
    void theJointPopulationIsLeftUntouchedInTheBox() {
        List<DoubleSolution> joint = new ArrayList<>(List.of(solution(0.0, 1.0), solution(0.5, 0.5), solution(1.0, 0.0)));
        List<DoubleSolution> before = new ArrayList<>(joint);

        survivors(joint, point(0, 0), point(2, 2));

        assertEquals(before, joint, "the caller's list must keep its members and order");
    }

    // ── The box of a master ───────────────────────────────────────────────────

    @Test
    void theBoxNeedsOneValuePerObjectiveOfTheProblem() {
        var exception = assertThrows(IllegalArgumentException.class,
                () -> SMSEMOA.boxFor(point(0, 0, 0), point(1, 1, 1), 2));

        assertAll(
                () -> assertEquals("the ideal and the reference point have 3 values, but the problem has 2 objectives",
                        exception.getMessage()),
                () -> assertEquals(new HypervolumeSelection(point(0, 0), point(1, 1)),
                        SMSEMOA.boxFor(point(0, 0), point(1, 1), 2)));
    }

    @Test
    void pointsThatMakeNoBoxForTheProblemFailBeforeTheRestServerStarts() {
        var problem = new ZDT1();
        var crossover = new SBXCrossover(0.9, 20);
        var mutation = new PolynomialMutation(1.0 / problem.numberOfVariables(), 20);
        var termination = new TerminationByEvaluations(10);

        var notABox = assertThrows(IllegalArgumentException.class, () -> new SMSEMOA<>("localhost", 0, problem, 10,
                crossover, mutation, termination, point(0, 0), point(1, 0), null));
        var notTheObjectives = assertThrows(IllegalArgumentException.class, () -> new SMSEMOA<>("localhost", 0, problem,
                10, crossover, mutation, termination, point(0, 0, 0), point(1, 1, 1), null));

        assertAll(
                () -> assertTrue(notABox.getMessage().startsWith("the reference point must be greater"),
                        notABox.getMessage()),
                () -> assertTrue(notTheObjectives.getMessage().endsWith("but the problem has 2 objectives"),
                        notTheObjectives.getMessage()),
                () -> assertNull(SteadyStateMaster.getInstance(), "no master was left behind"));
    }

    @Test
    void theWarningForAValueBeyondTheIdealPointNamesTheSolutionAndTheObjective() {
        var box = new HypervolumeSelection(point(0, 10), point(2, 30));

        assertAll(
                () -> assertNull(SMSEMOA.beyondIdeal(box, point(0, 10)), "on the ideal point"),
                () -> assertEquals("SMS-EMOA: a feasible solution, [0.5, 9.0], is better than the ideal point "
                        + "[0.0, 10.0] in objective 1. Values beyond the ideal point are not clipped: they enlarge the "
                        + "hypervolume of their solution. A lower ideal point keeps the front inside the box (reported "
                        + "once per box)", SMSEMOA.beyondIdeal(box, point(0.5, 9))));
    }

    // ── constantObjective ─────────────────────────────────────────────────────

    @Test
    void constantObjectiveFindsTheFirstObjectiveWithASingleValue() {
        assertEquals(1, SMSEMOA.constantObjective(List.of(solution(0.0, 5.0, 7.0), solution(1.0, 5.0, 7.0))));
        assertEquals(-1, SMSEMOA.constantObjective(List.of(solution(0.0, 5.0), solution(1.0, 6.0))));
        assertEquals(-1, SMSEMOA.constantObjective(List.of()), "no solution, no constant objective");
    }

    @Test
    void zeroAndNegativeZeroCountAsTheSameValue() {
        assertEquals(1, SMSEMOA.constantObjective(List.of(solution(0.0, 0.0), solution(1.0, -0.0))),
                "the hypervolume compares with ==, so -0.0 and 0.0 are the same value to it");
    }
}
