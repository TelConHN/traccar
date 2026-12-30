package org.traccar.handler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FuelRateTest {

    private static final double STEP = 12.8;

    private long minute = 1;
    private FuelRate rate = new FuelRate();

    /** Un uso, con lo que bajó el sensor contado al final, y dos horas apagado. */
    private void use(double base, int minutes, double spent) {
        for (int i = 0; i < minutes; i++) {
            rate.add(minute++ * 60_000, true, base, 0, STEP);
        }
        for (int i = 0; i < 120; i++) {
            rate.add(minute++ * 60_000, false, base, i == 30 ? spent : 0, STEP);
        }
    }

    @Test
    public void testStartsWithWhatTelconPutAndLearnsFromUses() {
        use(30, 120, 50);
        assertEquals(27.5, rate.current(STEP), 0.1); // (30 x 2 h + 50 L) / 4 h
    }

    @Test
    public void testShortUsesWaitForTheSensor() {
        use(30, 18, 0);
        assertEquals(30, rate.current(STEP)); // todavía no dice nada
        use(30, 18, STEP);
        assertEquals(28, rate.current(STEP), 0.1); // 72.8 L / 2.6 h
    }

    @Test
    public void testSensorThatNeverDropsLowersTheRate() {
        for (int i = 0; i < 20; i++) {
            use(30, 18, 0);
        }
        assertTrue(rate.current(STEP) < 15);
        assertTrue(rate.current(STEP) >= 10); // nunca menos de un tercio de lo que puso Telcon
    }

    @Test
    public void testFollowsAnotherLoadConnected() {
        for (int i = 0; i < 4; i++) {
            use(30, 120, 60);
        }
        assertEquals(30, rate.current(STEP), 0.1);
        for (int i = 0; i < 8; i++) {
            use(30, 120, 120);
        }
        assertTrue(rate.current(STEP) > 50);
    }

    @Test
    public void testNewValueFromTelconStartsOver() {
        use(30, 120, 50);
        rate.add(minute++ * 60_000, false, 40, 0, STEP);
        assertEquals(40, rate.current(STEP));
    }

    @Test
    public void testWithoutValueLearnsFromLongUse() {
        use(0, 18, 0);
        assertEquals(0, rate.current(STEP));
        use(0, 102, 51.2);
        assertEquals(25.6, rate.current(STEP), 0.1); // 51.2 L / 2 h
    }

    @Test
    public void testRestartContinues() {
        use(30, 120, 50);
        use(30, 18, 0);
        FuelRate again = FuelRate.restore(rate.state(), (minute - 1) * 60_000, false);
        assertEquals(rate.current(STEP), again.current(STEP), 0.01);
        assertEquals(rate.state(), again.state());
        assertEquals(0, FuelRate.restore("dañado", 1, false).current(STEP));
    }

}
