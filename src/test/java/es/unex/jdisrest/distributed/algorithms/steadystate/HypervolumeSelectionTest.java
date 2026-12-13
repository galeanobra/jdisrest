package es.unex.jdisrest.distributed.algorithms.steadystate;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The fixed box of {@link HypervolumeSelection}: which points make one, the contributions measured
 * in it (normalized, with one, two and more objectives, beyond the reference point and beyond the
 * ideal point), which solution SMS-EMOA discards, and the hypervolume of a front in the box.
 */
class HypervolumeSelectionTest {

    private static final double DELTA = 1e-12;

    /** A box whose objectives have different scales, so that normalization matters. */
    private static final HypervolumeSelection BOX = new HypervolumeSelection(new double[] {0, 10}, new double[] {2, 30});

    static double[] point(double... values) {
        return values;
    }

    // ── Points ────────────────────────────────────────────────────────────────

    @Test
    void pointsThatCannotMakeABoxAreRejectedWithTheReason() {
        double[] two = {0, 0};
        assertAll(
                () -> assertEquals("the ideal and the reference point are required",
                        HypervolumeSelection.check(null, two)),
                () -> assertEquals("the ideal and the reference point are required",
                        HypervolumeSelection.check(two, null)),
                () -> assertEquals("the ideal and the reference point need one value per objective, as many in both,"
                        + " got 0 and 0", HypervolumeSelection.check(new double[0], new double[0])),
                () -> assertEquals("the ideal and the reference point need one value per objective, as many in both,"
                        + " got 2 and 3", HypervolumeSelection.check(two, new double[] {1, 1, 1})),
                () -> assertEquals("the ideal and the reference point must be finite, got [NaN, 0.0] and [1.0, 1.0]",
                        HypervolumeSelection.check(point(Double.NaN, 0), point(1, 1))),
                () -> assertEquals("the ideal and the reference point must be finite, got [0.0, 0.0] and"
                                + " [1.0, Infinity]",
                        HypervolumeSelection.check(two, point(1, Double.POSITIVE_INFINITY))),
                () -> assertEquals("the reference point must be greater than the ideal point in every objective,"
                        + " got [0.0, 0.0] and [1.0, 0.0]", HypervolumeSelection.check(two, point(1, 0))),
                () -> assertEquals("the reference point must be greater than the ideal point in every objective,"
                        + " got [0.0, 2.0] and [1.0, 1.0]", HypervolumeSelection.check(point(0, 2), point(1, 1))),
                () -> assertEquals("the box between the ideal and the reference point is too large to measure in"
                                + " objective 1, got [0.0, -1.0E308] and [1.0, 1.0E308]",
                        HypervolumeSelection.check(point(0, -1e308), point(1, 1e308))),
                () -> assertNull(HypervolumeSelection.check(point(-5, 0.5), point(-4, 0.75)), "a valid box"));
    }

    @Test
    void theConstructorThrowsTheReason() {
        var exception = assertThrows(IllegalArgumentException.class,
                () -> new HypervolumeSelection(point(0, 0), point(1, 0)));

        assertEquals(HypervolumeSelection.check(point(0, 0), point(1, 0)), exception.getMessage());
    }

    @Test
    void theBoxKeepsCopiesOfItsPoints() {
        double[] ideal = {0, 10};
        double[] reference = {2, 30};
        var box = new HypervolumeSelection(ideal, reference);

        ideal[0] = -100;
        reference[0] = 100;
        box.idealPoint()[1] = -100;
        box.referencePoint()[1] = 100;

        assertAll(
                () -> assertArrayEquals(point(0, 10), box.idealPoint()),
                () -> assertArrayEquals(point(2, 30), box.referencePoint()),
                () -> assertEquals(2, box.numberOfObjectives()),
                () -> assertEquals("ideal point [0.0, 10.0], reference point [2.0, 30.0]", box.toString()));
    }

    @Test
    void boxesWithTheSamePointsAreEqual() {
        var same = new HypervolumeSelection(point(0, 10), point(2, 30));
        var other = new HypervolumeSelection(point(0, 10), point(2, 31));

        assertAll(
                () -> assertEquals(BOX, same),
                () -> assertEquals(BOX.hashCode(), same.hashCode()),
                () -> assertNotEquals(BOX, other),
                () -> assertNotEquals(BOX, null));
    }

    // ── Contributions ─────────────────────────────────────────────────────────

    @Test
    void twoObjectivesAreNormalizedIntoTheBoxBeforeTheContributionsAreMeasured() {
        // Normalized by the ranges 2 and 20: (0.25, 0.6), (0.5, 0.3) and (0.75, 0.1). Each
        // contributes the rectangle up to the next point and the previous one, or the reference
        // point (1, 1): 0.25 * 0.4, 0.25 * 0.3 and 0.25 * 0.2.
        double[] contributions = BOX.contributions(List.of(point(0.5, 22), point(1, 16), point(1.5, 12)));

        assertArrayEquals(point(0.1, 0.075, 0.05), contributions, DELTA);
    }

    @Test
    void threeObjectivesAreMeasuredByExclusion() {
        // Normalized by the ranges 10, 1 and 100: (0.1, 0.5, 0.5), (0.5, 0.2, 0.5) and
        // (0.5, 0.5, 0.4). Each pair, and the three, dominate [0.5, 1]^3 together (0.125), so each
        // contributes its own box minus 0.125: 0.9 * 0.25, 0.8 * 0.25 and 0.6 * 0.25.
        var box = new HypervolumeSelection(point(0, 0, 100), point(10, 1, 200));

        double[] contributions = box.contributions(List.of(point(1, 0.5, 150), point(5, 0.2, 150), point(5, 0.5, 140)));

        assertArrayEquals(point(0.1, 0.075, 0.025), contributions, DELTA);
    }

    @Test
    void oneObjectiveCreditsOnlyAnUnsharedBestValue() {
        var box = new HypervolumeSelection(point(0), point(10));

        assertAll(
                () -> assertArrayEquals(point(0.3, 0), box.contributions(List.of(point(2), point(5))), DELTA,
                        "the best value contributes the gap to the next one"),
                () -> assertArrayEquals(point(0.6), box.contributions(List.of(point(4))), DELTA,
                        "alone, the gap to the reference point"),
                () -> assertArrayEquals(point(0, 0, 0), box.contributions(List.of(point(3), point(3), point(6))), DELTA,
                        "a shared best value contributes nothing"));
    }

    @Test
    void aSolutionBeyondTheReferencePointContributesMinusItsDistanceFromTheBox() {
        // (2.5, 12) is 0.25 beyond the box once normalized, (1, 40) 0.5 and (3, 50) 0.5 + 1; (2, 12)
        // lies on its boundary. None of them changes what the others contribute.
        double[] contributions = BOX.contributions(List.of(point(0.5, 22), point(2.5, 12), point(1, 16), point(1, 40),
                point(1.5, 12), point(2, 12), point(3, 50)));

        assertArrayEquals(point(0.1, -0.25, 0.075, -0.5, 0.05, 0, -1.5), contributions, DELTA);
    }

    @Test
    void anObjectiveThatIsNotANumberOrInfinitePutsItsSolutionInfinitelyFar() {
        double[] contributions = BOX.contributions(List.of(point(Double.NaN, 12), point(0.5, 22),
                point(Double.NEGATIVE_INFINITY, 12), point(1, Double.POSITIVE_INFINITY)));

        assertAll(
                () -> assertEquals(Double.NEGATIVE_INFINITY, contributions[0], "not a number"),
                () -> assertEquals(0.4 * 0.75, contributions[1], DELTA, "alone in the box"),
                () -> assertEquals(Double.NEGATIVE_INFINITY, contributions[2], "an infinitely good value is a failure too"),
                () -> assertEquals(Double.NEGATIVE_INFINITY, contributions[3], "infinite"));
    }

    @Test
    void aValueBeyondTheIdealPointIsNotClipped() {
        // (-1, 22) is (-0.5, 0.6) once normalized: its rectangle reaches 0.5, the first value of
        // the next point, from -0.5, not from 0.
        double[] contributions = BOX.contributions(List.of(point(-1, 22), point(1, 16), point(1.5, 12)));

        assertEquals(1.0 * 0.4, contributions[0], DELTA);
    }

    @Test
    void aSolutionWithAnotherNumberOfObjectivesIsRejected() {
        var exception = assertThrows(IllegalArgumentException.class,
                () -> BOX.contributions(List.of(point(0.5, 22), point(1, 16, 0))));

        assertEquals("the box has 2 objectives, but a solution has 3", exception.getMessage());
    }

    @Test
    void noSolutionHasNoContribution() {
        assertArrayEquals(new double[0], BOX.contributions(List.of()));
    }

    // ── The solution to discard ───────────────────────────────────────────────

    @Test
    void theSmallestContributionIsDiscarded() {
        assertAll(
                () -> assertEquals(2, BOX.leastContributor(List.of(point(0.5, 22), point(1, 16), point(1.5, 12)))),
                () -> assertEquals(1, BOX.leastContributor(List.of(point(0.5, 22), point(1, 40), point(2.5, 12))),
                        "beyond the box, the farthest goes first"),
                () -> assertEquals(0, BOX.leastContributor(List.of(point(Double.NaN, 12), point(3, 50))),
                        "a failed evaluation goes before anything else"),
                () -> assertEquals(0, BOX.leastContributor(List.of(point(1, 16))), "a single solution"));
    }

    @Test
    void onATieTheLastOfTheSmallestIsDiscarded() {
        // Two solutions with the same objectives contribute nothing: the second one goes.
        assertAll(
                () -> assertEquals(2, BOX.leastContributor(List.of(point(0.5, 22), point(1, 16), point(1, 16)))),
                () -> assertEquals(1, BOX.leastContributor(List.of(point(1, 16), point(1, 16), point(0.5, 22)))),
                () -> assertEquals(1, BOX.leastContributor(List.of(point(2, 12), point(2, 12))), "on the boundary"));
    }

    @Test
    void thereIsNothingToDiscardWithoutSolutions() {
        var exception = assertThrows(IllegalArgumentException.class, () -> BOX.leastContributor(List.of()));

        assertEquals("there is no solution to choose from", exception.getMessage());
    }

    // ── Beyond the ideal point ────────────────────────────────────────────────

    @Test
    void theFirstObjectiveBetterThanTheIdealPointIsFound() {
        assertAll(
                () -> assertEquals(1, BOX.objectiveBeyondIdeal(point(0.5, 9))),
                () -> assertEquals(0, BOX.objectiveBeyondIdeal(point(-1, 9))),
                () -> assertEquals(-1, BOX.objectiveBeyondIdeal(point(0, 10)), "on the ideal point is not beyond it"),
                () -> assertEquals(-1, BOX.objectiveBeyondIdeal(point(Double.NaN, 40)), "not a number is not better"));
    }

    // ── The hypervolume of a front ────────────────────────────────────────────

    @Test
    void theHypervolumeOfAFrontIsMeasuredInTheNormalizedBox() {
        // (1, 20) is halfway between the points of BOX in both objectives, (0.4, 26) normalizes to
        // (0.2, 0.8), and (1.5, 25) to (0.75, 0.75), which (1, 20) betters.
        assertAll(
                () -> assertEquals(0.25, BOX.hypervolume(List.of(point(1, 20))), DELTA),
                () -> assertEquals(1.0, BOX.hypervolume(List.of(point(0, 10))), DELTA, "the ideal point fills the box"),
                () -> assertEquals(0.31, BOX.hypervolume(List.of(point(1, 20), point(0.4, 26))), DELTA,
                        "the region the solutions better, counted once"),
                () -> assertEquals(0.25, BOX.hypervolume(List.of(point(1, 20), point(1.5, 25))), DELTA,
                        "a solution another one betters adds nothing"),
                () -> assertEquals(0.0, BOX.hypervolume(List.of()), "no solution"));
    }

    @Test
    void solutionsOnOrBeyondTheReferencePointOrNotANumberAddNothing() {
        assertAll(
                () -> assertEquals(0.0, BOX.hypervolume(List.of(point(2, 20), point(1, 30), point(3, 40)))),
                () -> assertEquals(0.25, BOX.hypervolume(List.of(point(1, 20), point(0.5, 31))), DELTA),
                () -> assertEquals(0.25, BOX.hypervolume(List.of(point(1, 20), point(Double.NaN, 12))), DELTA),
                () -> assertEquals(0.0, BOX.hypervolume(List.of(point(Double.NEGATIVE_INFINITY, 12))),
                        "infinitely far, as for the contributions"));
    }

    @Test
    void aSolutionBeyondTheIdealPointCountsAsFarAsItGoes() {
        // (-1, 10) normalizes to (-0.5, 0): the box is not clipped, so the hypervolume exceeds 1.
        assertEquals(1.5, BOX.hypervolume(List.of(point(-1, 10))), DELTA);
    }

    @Test
    void oneThreeAndFourObjectivesAreMeasuredToo() {
        var one = new HypervolumeSelection(new double[] {10}, new double[] {20});
        var three = new HypervolumeSelection(new double[] {0, 0, 0}, new double[] {1, 1, 1});
        var four = new HypervolumeSelection(new double[] {0, 10, -1, 0}, new double[] {2, 30, 1, 100});

        assertAll(
                () -> assertEquals(0.75, one.hypervolume(List.of(point(15), point(12.5), point(19))), DELTA,
                        "the best value"),
                () -> assertEquals(0.0, one.hypervolume(List.of(point(20), point(25))), "on or beyond the reference"),
                () -> assertEquals(0.1875, three.hypervolume(List.of(point(0.5, 0.5, 0.5), point(0, 0.5, 0.75))),
                        DELTA),
                () -> assertEquals(0.0625, four.hypervolume(List.of(point(1, 20, 0, 50))), DELTA,
                        "halfway in every objective"));
    }

    @Test
    void theHypervolumeLeavesTheFrontAsItIs() {
        double[] solution = point(1, 20);

        BOX.hypervolume(List.of(solution));

        assertArrayEquals(point(1, 20), solution);
    }

    @Test
    void aFrontWithAnotherNumberOfObjectivesIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> BOX.hypervolume(List.of(point(1, 20, 3))));
    }
}
