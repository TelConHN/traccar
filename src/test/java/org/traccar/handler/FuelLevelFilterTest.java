package org.traccar.handler;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.DoubleUnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Banco de pruebas: un tanque simulado con el ruido medido en el generador de Ingelmec (7-9 dic 2026): pasos de
 * 0.01 V (12.83 L), ruido por lectura de 0.0018 V, deriva diaria de ±0.75 paso (madrugada abajo), mesetas falsas de
 * 0.3-0.6 paso por 1-4 h, lecturas cada 8-60 s. Cada caso corre con 20 ruidos distintos.
 */
public class FuelLevelFilterTest {

    private static final double L_PER_STEP = 12.83;
    private static final int SEEDS = 20;
    private static final DoubleUnaryOperator LITERS = v -> 500 + (v - 0.38) / 0.01 * L_PER_STEP;

    private static double volts(double liters) {
        return 0.38 + (liters - 500) / L_PER_STEP * 0.01;
    }

    static final class World {
        private final Random random;
        private final double level0;
        private double drift = 0.75;
        private final List<double[]> changes = new ArrayList<>();     // inicio h, fin h, litros
        private final List<double[]> on = new ArrayList<>();          // inicio h, fin h, litros por hora
        private final List<double[]> plateaus = new ArrayList<>();    // inicio h, rampa h, duración h, pasos
        private final List<double[]> offline = new ArrayList<>();     // inicio h, fin h
        private final List<double[]> spikes = new ArrayList<>();      // h, voltios
        private final List<Double> restarts = new ArrayList<>();      // h

        World(int seed) {
            random = new Random(seed);
            level0 = 500 + random.nextDouble() * L_PER_STEP;
            for (int i = 0; i < 3; i++) {
                plateaus.add(new double[] {random.nextDouble() * 72, 1 / 3.0 + random.nextDouble() * 2 / 3.0,
                        1 + random.nextDouble() * 3, (random.nextBoolean() ? 1 : -1) * (0.3 + random.nextDouble() * 0.3)});
            }
        }

        double fuel(double h) {
            double x = level0;
            for (double[] c : changes) {
                x += h >= c[1] ? c[2] : h > c[0] ? c[2] * (h - c[0]) / (c[1] - c[0]) : 0;
            }
            for (double[] o : on) {
                double end = Math.min(h, o[1]);
                if (end > o[0]) {
                    x -= o[2] * (end - o[0]);
                }
            }
            return x;
        }

        double fake(double h) {
            double s = -drift * Math.cos(2 * Math.PI * ((h - 6) % 24) / 24);
            for (double[] p : plateaus) {
                double t = h - p[0];
                if (t >= 0 && t < p[1]) {
                    s += p[3] * t / p[1];
                } else if (t >= p[1] && t < p[1] + p[2]) {
                    s += p[3];
                } else if (t >= p[1] + p[2] && t < 2 * p[1] + p[2]) {
                    s += p[3] * (1 - (t - p[1] - p[2]) / p[1]);
                }
            }
            return s;
        }

        boolean ignition(double h) {
            return on.stream().anyMatch(o -> h >= o[0] && h < o[1]);
        }
    }

    record Result(double loaded, double lost, double spent, int changesShown, double finalError) {
    }

    static Result run(World w) {
        FuelLevelFilter filter = new FuelLevelFilter();
        int[] choices = {48, 48, 48, 60, 60, 20, 8};
        List<double[]> spikes = new ArrayList<>(w.spikes);
        List<Double> restarts = new ArrayList<>(w.restarts);
        Double lastShown = null;
        int changes = 0;
        double t = 0;
        double lastH = 0;
        while (t < 72 * 3600) {
            double h = t / 3600;
            boolean off = w.offline.stream().anyMatch(o -> h >= o[0] && h < o[1]);
            if (!off) {
                if (!restarts.isEmpty() && h >= restarts.get(0)) {
                    restarts.remove(0);
                    filter = new FuelLevelFilter(filter.saved());
                }
                double v = volts(w.fuel(h)) + w.fake(h) * 0.01 + w.random.nextGaussian() * 0.0018;
                v = Math.round(v / 0.01) * 0.01;
                for (int i = 0; i < spikes.size(); i++) {
                    if (Math.abs(spikes.get(i)[0] - h) < 30 / 3600.0) {
                        v = spikes.remove(i)[1];
                        break;
                    }
                }
                filter.add((long) (t * 1000), v, w.ignition(h), LITERS);
                Double shown = filter.shown();
                if (shown != null && lastShown != null && Math.abs(shown - lastShown) > 0.001) {
                    changes++;
                }
                lastShown = shown;
                lastH = h;
            }
            t += choices[w.random.nextInt(choices.length)];
        }
        double error = LITERS.applyAsDouble(filter.shown()) - w.fuel(lastH);
        return new Result(filter.loaded(), filter.lost(), filter.spent(), changes, error);
    }

    /** Cuántos de los 20 ruidos dan otra cosa que lo esperado (con margen de un paso del sensor). */
    private static int failures(Consumer<World> scenario, double loaded, double lost, double spent) {
        int bad = 0;
        for (int seed = 0; seed < SEEDS; seed++) {
            World w = new World(seed);
            scenario.accept(w);
            Result r = run(w);
            double tolerance = L_PER_STEP;
            boolean ok = Math.abs(r.loaded() - loaded) <= tolerance && Math.abs(r.lost() - lost) <= tolerance
                    && Math.abs(r.spent() - spent) <= Math.max(tolerance, spent * 0.15)
                    && Math.abs(r.finalError()) <= 1.5 * L_PER_STEP;
            if (!ok) {
                bad++;
            }
        }
        return bad;
    }

    private static Consumer<World> change(double hour, double minutes, double liters) {
        return w -> w.changes.add(new double[] {hour, hour + minutes / 60, liters});
    }

    @Test
    public void testNothingHappens() {
        assertTrue(failures(w -> { }, 0, 0, 0) <= 1);
        assertTrue(failures(w -> w.drift = 1.0, 0, 0, 0) <= 1);
        assertTrue(failures(w -> w.plateaus.add(new double[] {10, 0.5, 4, 0.6}), 0, 0, 0) <= 1);
        assertTrue(failures(w -> w.offline.add(new double[] {20, 26}), 0, 0, 0) <= 1);
        assertTrue(failures(w -> w.spikes.addAll(List.of(new double[] {20, 0}, new double[] {21, 5})), 0, 0, 0)
                <= 1);
    }

    @Test
    public void testShownValueStaysStill() {
        int most = 0;
        for (int seed = 0; seed < SEEDS; seed++) {
            most = Math.max(most, run(new World(seed)).changesShown());
        }
        assertTrue(most <= 4, "cambios del número en 3 días sin tocar el tanque: " + most);
    }

    @Test
    public void testLoads() {
        for (double liters : new double[] {26, 40, 60, 100, 200, 400}) {
            for (double minutes : new double[] {1, 10}) {
                int bad = failures(change(30, minutes, liters), liters, 0, 0);
                assertTrue(bad <= 2, "carga de " + liters + " L en " + minutes + " min: " + bad + " de 20");
            }
        }
        assertTrue(failures(change(30, 45, 100), 100, 0, 0) <= 2, "a cubetas");
        assertTrue(failures(w -> {
            w.offline.add(new double[] {29, 33});
            change(31, 5, 60).accept(w);
        }, 60, 0, 0) <= 2, "cargada sin reportar");
    }

    @Test
    public void testSmallFastChanges() {
        assertTrue(failures(change(30, 1, 20), 20, 0, 0) <= 5);
        assertTrue(failures(change(30, 2, -13), 0, 13, 0) <= 6);
    }

    @Test
    public void testDrops() {
        for (double liters : new double[] {26, 30, 60, 100}) {
            for (double minutes : new double[] {2, 30}) {
                int bad = failures(change(30, minutes, -liters), 0, liters, 0);
                assertTrue(bad <= 2, "pérdida de " + liters + " L en " + minutes + " min: " + bad + " de 20");
            }
        }
        assertTrue(failures(change(30, 120, -100), 0, 100, 0) <= 4, "goteo de 2 h");
    }

    @Test
    public void testEngine() {
        assertTrue(failures(w -> w.on.add(new double[] {30, 32, 40}), 0, 0, 80) <= 2);
        assertTrue(failures(w -> w.on.add(new double[] {30, 31, 60}), 0, 0, 60) <= 2);
        assertTrue(failures(w -> {
            w.on.add(new double[] {30, 32, 20});
            change(31, 3, 60).accept(w);
        }, 60, 0, 40) <= 4, "carga con el motor encendido");
    }

    @Test
    public void testRestarts() {
        assertTrue(failures(w -> w.restarts.addAll(List.of(20.0, 45.0)), 0, 0, 0) <= 1);
        assertTrue(failures(w -> {
            change(30, 20, -60).accept(w);
            w.restarts.add(30 + 10 / 60.0);
        }, 0, 60, 0) <= 2, "reinicio a mitad de un robo");
    }

    /** Un consumo que a mediodía cierra en 0.35, y después el sensor marca casi siempre {@code later}. */
    private static FuelLevelFilter afterRun(double later, int restartAt, int hours) {
        FuelLevelFilter filter = new FuelLevelFilter();
        List<double[]> seen = new ArrayList<>();
        for (int i = 0; i < (30 + hours) * 60; i++) {
            boolean on = i >= 28 * 60 && i < 30 * 60;
            double value = i < 28 * 60 ? 0.38 : on ? 0.38 - Math.round((i - 28 * 60) / 40.0) * 0.01
                    : i < 34 * 60 ? 0.35 : i % 4 == 0 ? 0.35 : later;
            if (i == restartAt) {
                filter = new FuelLevelFilter(filter.saved());
                for (double[] r : seen) {
                    filter.settleReading((long) r[0], r[1], r[2] > 0);
                }
            }
            filter.add(i * 60_000L, value, on, LITERS);
            seen.add(new double[] {i * 60_000L, value, on ? 1 : 0});
        }
        return filter;
    }

    @Test
    public void testSettlesOneStepTheDayAfter() {
        assertEquals(0.35, afterRun(0.34, -1, 20).shown(), 1e-9); // todavía no pasó un día
        FuelLevelFilter filter = afterRun(0.34, -1, 40);
        assertEquals(0.34, filter.shown(), 1e-9);
        assertEquals(3 * L_PER_STEP, filter.spent(), 0.01); // los contadores no se tocan: lo suma el informe
        assertEquals(0, filter.lost(), 0.01);
        assertEquals(0, filter.saved().settle().since()); // una sola vez
        assertEquals(0.34, afterRun(0.34, 45 * 60, 40).shown(), 1e-9); // con un reinicio en medio
        assertEquals(0.35, afterRun(0.35, -1, 40).shown(), 1e-9); // si estaba bien, no cambia
    }

    @Test
    public void testShortRunsAreUseAndNotLoss() {
        // 12 días con dos encendidos diarios de 10 min que gastan 0.2 pasos cada uno: ninguno se ve por sí solo.
        for (int seed = 0; seed < SEEDS; seed++) {
            Random random = new Random(seed);
            double start = 0.38 + (random.nextDouble() - 0.5) * 0.01;
            FuelLevelFilter filter = new FuelLevelFilter();
            double level = start;
            for (int i = 0; i < 14 * 24 * 60; i++) {
                int minute = i % (24 * 60);
                boolean on = i >= 2 * 24 * 60 && (minute >= 530 && minute < 540 || minute >= 1070 && minute < 1080);
                level -= on ? 0.002 / 10 : 0;
                double day = -0.004 * Math.cos(2 * Math.PI * (minute / 60.0 - 6) / 24);
                double value = Math.round((level + day + random.nextGaussian() * 0.0018) * 100) / 100.0;
                filter.add(i * 60_000L, value, on, LITERS);
            }
            assertEquals(0, filter.lost(), 0.01, "no es pérdida, ruido " + seed);
            assertEquals(0, filter.loaded(), 0.01);
            assertTrue(Math.abs(filter.shown() - level) <= 0.0151, "ruido " + seed + ": " + filter.shown() + " " + level);
            assertTrue(filter.saved().settle().done() > 0);
        }
    }

    @Test
    public void testDoesNotSettleWithoutAChange() {
        // Sin consumo ni carga, que el sensor pase el día un paso abajo es temperatura: lo mostrado no se mueve.
        FuelLevelFilter filter = new FuelLevelFilter();
        for (int i = 0; i < 96 * 60; i++) {
            filter.add(i * 60_000L, i < 30 * 60 ? 0.38 : 0.37, false, LITERS);
        }
        assertTrue(filter.shown() == 0.38 || filter.lost() > 0, "si cambia, queda contado");
    }

    @Test
    public void testShownIsAlwaysAMarkedValue() {
        FuelLevelFilter filter = new FuelLevelFilter();
        for (int i = 0; i < 200; i++) {
            filter.add(i * 60_000L, i % 3 == 0 ? 0.39 : 0.38, false, LITERS);
            double shown = filter.shown();
            assertEquals(Math.round(shown * 100) / 100.0, shown, 1e-9);
        }
    }

}
