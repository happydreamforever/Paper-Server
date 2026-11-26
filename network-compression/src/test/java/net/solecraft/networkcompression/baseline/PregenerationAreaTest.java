package net.solecraft.networkcompression.baseline;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class PregenerationAreaTest {
    @Test void aRadiusIsTakenAroundSpawnOrAroundTheGivenPlace() {
        assertArrayEquals(new int[] {-3, -1, 3, 5}, PregenerationArea.chunks(new String[] {"50"}, 7, 40));
        assertArrayEquals(new int[] {-7, 56, 1, 64}, PregenerationArea.chunks(new String[] {"64", "-40", "960"}, 7, 40));
    }

    @Test void anAreaMayBeNamedByAnyTwoOfItsCorners() {
        assertArrayEquals(new int[] {-2, 0, 6, 3}, PregenerationArea.chunks(new String[] {"area", "100", "0", "-20", "60"}, 0, 0));
    }

    @Test void otherFormsAndNumbersAreRefused() {
        assertNull(PregenerationArea.chunks(new String[] {"1", "2"}, 0, 0));
        assertNull(PregenerationArea.chunks(new String[] {"area", "1", "2"}, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> PregenerationArea.chunks(new String[] {"big"}, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> PregenerationArea.chunks(new String[] {"-5"}, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> PregenerationArea.chunks(new String[] {"2000000000"}, 0, 0));
    }

    @Test void wholeRegionsAreListedFromTheCentreOutwards() {
        List<Long> regions = Pregeneration.regions(-8, 0, 15, 20);
        assertEquals(9, regions.size());
        assertEquals(BaselineWorld.regionKey(0, 1), regions.get(0));
        assertEquals(9, regions.stream().distinct().count());
        assertThrows(IllegalArgumentException.class, () -> Pregeneration.regions(-2000, -2000, 2000, 2000));
    }
}
