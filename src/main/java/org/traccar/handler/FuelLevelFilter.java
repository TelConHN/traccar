/*
 * Copyright 2026 Telconhn
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.handler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleUnaryOperator;

/**
 * Nivel de un sensor de combustible por voltaje, sin el ruido del GPS y sin perder cargas ni pérdidas reales.
 *
 * <p>El GPS mide en pasos de 0.01 V. Con el nivel en el borde de dos pasos alterna entre ellos, y la temperatura lo
 * mueve hasta un paso entre el día y la noche. Nada de eso es combustible. Medido en el generador de Ingelmec
 * (7-9 dic 2026): el promedio de 20 min antes contra 20 min después de cualquier momento nunca se separó más de
 * 0.6 pasos; una carga real de un paso se separa 1.
 *
 * <ul>
 * <li><b>Lo que se muestra</b> es siempre un voltaje que el sensor marcó, y solo cambia con una carga, una pérdida o
 * el consumo con el motor encendido. Las primeras 24 h (un ciclo de temperatura) es el que más ha marcado, sin contar
 * nada. Los litros que se cuentan son la diferencia entre dos valores mostrados: inicio + cargado - gastado - perdido
 * = ahora, sin restos.
 * <li><b>Por dentro</b> se lleva un nivel fino (promedio) que con el motor apagado solo se mueve a la velocidad de la
 * temperatura ({@link #DRIFT}). Si el promedio de 20 min se separa {@link #THETA} pasos, empieza un cambio; se espera
 * a que quede quieto {@link #QUIET} y se mide entero contra el nivel de antes.
 * <li>Un cambio chico (menos de {@link #SMALL} pasos) solo cuenta si fue brusco: la temperatura tarda media hora o más.
 * <li>Con el motor encendido lo que baja desde que arrancó se cuenta como gastado: mientras marcha, de a pasos
 * enteros que el ruido no alcanza; al apagar, con el tanque ya quieto, se cierra la cuenta.
 * <li>Después de cada consumo, carga o pérdida se comprueba lo mostrado: el cierre se mide en minutos y la hora del día
 * lo puede dejar un paso arriba o abajo. Pasadas 24 h ({@link #CALIBRATE}), si otro voltaje estuvo claramente más
 * tiempo que el mostrado, se pasa a ese, una sola vez y hasta {@link #SETTLE_UNTIL}. No toca los contadores: el
 * informe se lo suma al día en que se gastó o se cargó (FuelReportProvider). Con los datos reales de ese generador:
 * corrige el consumo del 25 dic 2026 (0.35 a 0.34) y no cambia nada en los 15 días anteriores sin uso.
 * <li>Un encendido corto puede gastar menos de un paso y no contar nada. También se comprueba, pero solo hacia abajo:
 * varios seguidos suman un paso, y es gasto, no pérdida.
 * <li>Tras un apagón, lo que la temperatura pudo mover en ese tiempo no se cuenta.
 * </ul>
 *
 * <p>No hay nada aquí que dependa de un modelo de GPS ni de la forma del tanque: entra voltaje y tiempo, y los
 * litros salen de la función que se pasa (la curva de la calibración).
 */
public class FuelLevelFilter {

    static final double STEP = 0.01;
    static final long MINUTE = 60_000;
    static final long W = 20 * MINUTE;
    static final double THETA = 0.8;
    static final double DRIFT = 0.3;            // pasos por hora
    static final double FAST = 2.5;
    static final double SETTLE = 0.3;
    static final long QUIET = 15 * MINUTE;
    static final double MIN_EVENT = 0.85;
    static final double SMALL = 1.5;
    static final double SHARP = 0.7;
    static final long ENGINE_TAIL = 10 * MINUTE;
    static final long GAP = 10 * MINUTE;
    static final double OUTLIER = 3.0;
    static final double SHOW_HYST = 2.5;        // la temperatura mueve hasta ~1.5 pasos
    static final long WARMUP = 10 * MINUTE;
    static final long CALIBRATE = 24 * 60 * MINUTE;     // un ciclo de temperatura completo
    static final long SETTLE_UNTIL = 3 * CALIBRATE;
    static final long SETTLE_SEEN = 18 * 60 * MINUTE;   // cuánto de esas 24 h hay que haber visto
    static final double SETTLE_RATIO = 1.5;
    static final double SETTLE_MAX = 1.5;
    static final long KEEP = 3 * 60 * MINUTE;

    /** Lo que se guarda en cada posición para seguir igual tras un reinicio. */
    public record Saved(
            double level, double shown, double loaded, double spent, double lost, long time, boolean calibrating,
            Settle settle) {
    }

    /**
     * La comprobación pendiente. since: desde cuándo cuenta (0 = ninguna); run: el consumo o la carga que se comprueba;
     * down: solo puede bajar; done: el último que se corrigió (0 = ninguno).
     */
    public record Settle(long since, long run, boolean down, long done) {
        public static final Settle NONE = new Settle(0, 0, false, 0);
    }

    private record Reading(long time, double value) {
    }

    private final ArrayDeque<Reading> buffer = new ArrayDeque<>();
    private final List<Reading> pending = new ArrayList<>();
    private final List<Reading> warm = new ArrayList<>();
    private final Map<Long, Integer> marks = new HashMap<>();
    private long calibrateUntil;
    private final ArrayDeque<Reading> settle = new ArrayDeque<>();
    private long settleSince;       // desde cuándo cuenta la comprobación pendiente; 0 = ninguna
    private long settleRun;
    private boolean settleDown;
    private long settleDone;

    private Double level;
    private long levelTime;
    private long segmentStart;
    private Double shown;
    private double loaded;
    private double spent;
    private double lost;
    private Long lastTime;
    private Long lastOn;
    private double gapAllow;
    private boolean gapRebase;

    private boolean changing;
    private double ref;
    private long refTime;
    private double refSlope;
    private double shownBefore;
    private long changeStart;
    private boolean changeEngine;
    private boolean fromGap;
    private Long quietSince;
    private long episode;
    private Double live;

    private Long runStart;
    private double runRef;
    private double runLow;
    private long runCounted;
    private Long runQuiet;
    private long runEnd;
    private double changeRunRef;
    private long changeRunCounted;

    public FuelLevelFilter() {
    }

    public FuelLevelFilter(Saved saved) {
        level = saved.level();
        shown = saved.shown();
        loaded = saved.loaded();
        spent = saved.spent();
        lost = saved.lost();
        lastTime = saved.time();
        levelTime = saved.time();
        segmentStart = saved.time();
        gapRebase = true;
        settleSince = saved.settle().since();
        settleRun = saved.settle().run();
        settleDown = saved.settle().down();
        settleDone = saved.settle().done();
    }

    /** Tras un reinicio con una comprobación pendiente: las lecturas que ya se habían visto. */
    public void settleReading(long time, double value, boolean ignition) {
        if (settleSince != 0 && time > settleSince && !ignition && (lastTime == null || time <= lastTime)) {
            settle.add(new Reading(time, value));
        }
    }

    public Saved saved() {
        return level == null ? null : new Saved(level, shown, loaded, spent, lost, lastTime, calibrateUntil != 0,
                new Settle(settleSince, settleRun, settleDown, settleDone));
    }

    /**
     * Sigue los contadores de antes. Para un filtro que se rearmó leyendo las lecturas de atrás: lo de esas
     * lecturas ya se contó (o es de antes de que existieran los contadores) y no se cuenta otra vez.
     */
    public void keepCounters(double loaded, double spent, double lost) {
        this.loaded = loaded;
        this.spent = spent;
        this.lost = lost;
    }

    /** Voltaje que se muestra (uno que el sensor marcó), o null si todavía no hay. */
    public Double shown() {
        return shown;
    }

    public double loaded() {
        return loaded;
    }

    public double spent() {
        return spent;
    }

    public double lost() {
        return lost;
    }

    /** Mientras hay un cambio en curso (sin motor): el voltaje que marca ahora, para avisar antes de terminar. */
    public Double live() {
        return live;
    }

    /** Voltaje mostrado antes del cambio en curso. */
    public double shownBefore() {
        return shownBefore;
    }

    /** Número del cambio en curso, para avisar una sola vez por cambio. */
    public long episode() {
        return episode;
    }

    private boolean engine(long time) {
        return lastOn != null && time - lastOn <= ENGINE_TAIL;
    }

    private List<Reading> points(long from, long to) {
        List<Reading> result = new ArrayList<>();
        for (Reading r : buffer) {
            if (r.time > from && r.time <= to) {
                result.add(r);
            }
        }
        return result;
    }

    private static double mean(List<Reading> list) {
        double sum = 0;
        for (Reading r : list) {
            sum += r.value;
        }
        return sum / list.size();
    }

    /** El voltaje que más se repite (si empatan, el más cercano al promedio): uno que el sensor marcó. */
    private static double mode(Map<Long, Integer> counts, double average) {
        long best = 0;
        int bestCount = -1;
        for (Map.Entry<Long, Integer> e : counts.entrySet()) {
            int c = e.getValue();
            if (c > bestCount || c == bestCount
                    && Math.abs(e.getKey() / 1e6 - average) < Math.abs(best / 1e6 - average)) {
                best = e.getKey();
                bestCount = c;
            }
        }
        return best / 1e6;
    }

    /** Recta por mínimos cuadrados: {pendiente por ms, valor en el último tiempo}. */
    private static double[] fit(List<Reading> list) {
        int n = list.size();
        if (n < 5) {
            return new double[] {0, mean(list)};
        }
        double mt = 0;
        double mv = 0;
        for (Reading r : list) {
            mt += r.time;
            mv += r.value;
        }
        mt /= n;
        mv /= n;
        double num = 0;
        double den = 0;
        for (Reading r : list) {
            num += (r.time - mt) * (r.value - mv);
            den += (r.time - mt) * (r.time - mt);
        }
        double k = den == 0 ? 0 : num / den;
        return new double[] {k, mv + k * (list.get(n - 1).time - mt)};
    }

    /**
     * Agrega una lectura. Los litros se calculan con {@code liters} (NaN si no se sabe, por ejemplo bajo la zona
     * muerta): un cambio que no se puede pasar a litros no se cuenta.
     */
    public void add(long time, double value, boolean ignition, DoubleUnaryOperator liters) {
        if (lastTime != null && time <= lastTime) {
            return;
        }
        boolean gap = lastTime != null && time - lastTime > GAP;
        double gapHours = lastTime != null ? (time - lastTime) / 3_600_000.0 : 0;
        lastTime = time;

        if (level == null) {
            warm.add(new Reading(time, value));
            marks.merge(Math.round(value * 1e6), 1, Integer::sum);
            shown = mode(marks, mean(warm));
            if (time - warm.get(0).time < WARMUP) {
                return;
            }
            level = mean(warm);
            buffer.addAll(warm);
            levelTime = warm.get(0).time - 1;
            segmentStart = levelTime;
            calibrateUntil = warm.get(0).time + CALIBRATE;
            warm.clear();
            return;
        }
        if (calibrateUntil != 0 && time >= calibrateUntil) {
            endCalibration();
        }
        if (gap) {
            segmentStart = time - 1;
            levelTime = time;
            gapAllow = Math.min(1.5, DRIFT * gapHours);
            gapRebase = true;
        }
        if (ignition) {
            lastOn = time;
        }

        if (!accept(time, value)) {
            return;
        }
        while (!buffer.isEmpty() && buffer.peekFirst().time < time - KEEP) {
            buffer.pollFirst();
        }
        if (calibrateUntil != 0 && !engine(time)) {
            marks.merge(Math.round(value * 1e6), 1, Integer::sum);
            double best = mode(marks, level);
            // si dos valores van casi parejos, se queda el que está (no alterna)
            if (marks.get(Math.round(best * 1e6)) >= 1.5 * marks.getOrDefault(Math.round(shown * 1e6), 0)) {
                shown = best;
            }
        }
        if (changing) {
            changeStep(time, liters);
        } else {
            stableStep(time, liters);
        }
        settleStep(time, value);
    }

    /** Una lectura suelta muy lejos de las anteriores no entra; tres seguidas parecidas sí (fue de verdad). */
    private boolean accept(long time, double value) {
        List<Double> recent = new ArrayList<>();
        Iterator<Reading> it = buffer.descendingIterator();
        while (it.hasNext() && recent.size() < 7) {
            Reading r = it.next();
            if (r.time > segmentStart) {
                recent.add(r.value);
            }
        }
        if (recent.size() >= 5) {
            double[] sorted = recent.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            if (Math.abs(value - sorted[sorted.length / 2]) > OUTLIER * STEP) {
                pending.add(new Reading(time, value));
                if (pending.size() > 3) {
                    pending.remove(0);
                }
                if (pending.size() == 3) {
                    double min = Double.MAX_VALUE;
                    double max = -Double.MAX_VALUE;
                    for (Reading r : pending) {
                        min = Math.min(min, r.value);
                        max = Math.max(max, r.value);
                    }
                    if (max - min <= 1.01 * STEP) {
                        buffer.addAll(pending);
                        pending.clear();
                        return true;
                    }
                }
                return false;
            }
        }
        pending.clear();
        buffer.add(new Reading(time, value));
        return true;
    }

    private void stableStep(long time, DoubleUnaryOperator liters) {
        boolean running = engine(time);
        List<Reading> tail = new ArrayList<>();
        Iterator<Reading> it = buffer.descendingIterator();
        while (it.hasNext() && tail.size() < 3) {
            Reading r = it.next();
            if (r.time > segmentStart) {
                tail.add(r);
            }
        }
        if (tail.size() == 3) {
            boolean up = true;
            boolean down = true;
            for (Reading r : tail) {
                double d = (r.value - level) / STEP;
                up &= d >= FAST;
                down &= d <= -FAST;
            }
            if (up || down && !running) {
                begin(time);
                return;
            }
        }
        if (time - segmentStart < 10 * MINUTE) {
            return;
        }
        if (running) {
            if (runStart == null) {
                runStart = time;
                runRef = level;
                runLow = level;
                runCounted = 0;
            }
            runQuiet = null;
            runEnd = time;
            List<Reading> last = points(Math.max(segmentStart, time - W), time);
            if (last.isEmpty()) {
                return;
            }
            // al principio el promedio (se atrasa, pero no inventa); con 20 min de marcha, la recta del consumo
            double now = time - runStart >= W ? fit(last)[1] : mean(last);
            if ((now - runLow) / STEP >= THETA + 0.5 && time - segmentStart >= W) {
                begin(time);
                return;
            }
            runLow = Math.min(runLow, now);
            level = now;
            levelTime = time;
            // consumo contra el nivel de cuando arrancó: mientras marcha, de a pasos enteros cuando ya bajó 1.25
            // (el ruido no llega a eso); el resto se cierra al apagar, con el tanque quieto
            countRun((long) Math.floor((runRef - now) / STEP - 0.25), liters);
            return;
        }
        if (runStart != null) {
            // recién apagado: se espera a que quede quieto y se mide entero lo que bajó desde que arrancó
            List<Reading> a = points(time - 5 * MINUTE, time);
            List<Reading> b = points(time - 10 * MINUTE, time - 5 * MINUTE);
            if (a.size() < 3 || b.size() < 3) {
                return;
            }
            if (Math.abs(mean(a) - mean(b)) / STEP >= SETTLE) {
                runQuiet = null;
                return;
            }
            if (runQuiet == null) {
                runQuiet = time - 5 * MINUTE;
                return;
            }
            if (time - runQuiet < QUIET) {
                return;
            }
            double after = mean(points(runQuiet, time));
            double drop = (runRef - after) / STEP;
            // una marcha larga gasta: se redondea; una corta (minutos) puede no haber gastado nada y solo cuenta si
            // bajó más de lo que mueve el ruido
            double least = runEnd - runStart >= W ? 0.5 : MIN_EVENT;
            countRun(drop >= least ? Math.round(drop) : 0, liters);
            if (runCounted == 0 && calibrateUntil == 0) {
                settleShortRun();
            }
            level = after;
            levelTime = time;
            segmentStart = runQuiet;
            runStart = null;
            runQuiet = null;
            return;
        }
        List<Reading> last = points(Math.max(segmentStart, time - W), time);
        if (last.size() < 5) {
            return;
        }
        double m = mean(last);
        double deviation = (m - level) / STEP;
        if (gapRebase) {
            if (time - segmentStart < W) {
                return;
            }
            gapRebase = false;
            if (Math.abs(deviation) < SMALL + gapAllow) {
                level = m;          // lo que la temperatura movió durante el apagón
                levelTime = time;
                return;
            }
            fromGap = true;
            begin(time);
            return;
        }
        if (Math.abs(deviation) >= THETA && time - segmentStart >= W) {
            begin(time);
            return;
        }
        double step = DRIFT * STEP * (time - levelTime) / 3_600_000.0;
        level += Math.max(-step, Math.min(step, m - level));
        levelTime = time;
        // si el nivel se alejó de lo mostrado más de lo que mueve la temperatura (un goteo lento que no pasó por
        // un cambio), lo mostrado lo sigue de a pasos enteros y se cuenta
        if (Math.abs(level - shown) >= SHOW_HYST * STEP) {
            double marked = shown + Math.round((level - shown) / STEP) * STEP;
            count(shown, marked, liters, false);
            shown = marked;
        }
    }

    private void settleStep(long time, double value) {
        if (settleSince == 0) {
            return;
        }
        if (time - settleSince > SETTLE_UNTIL) {
            endSettle();
            return;
        }
        if (engine(time)) {
            return;
        }
        settle.add(new Reading(time, value));
        while (settle.peekFirst().time < time - CALIBRATE) {
            settle.pollFirst();
        }
        if (time - settleSince < CALIBRATE || changing || runStart != null || gapRebase) {
            return;
        }
        // cuánto tiempo estuvo en cada voltaje (y no cuántas veces: a ratos reporta más seguido)
        Map<Long, Long> spans = new HashMap<>();
        long seen = 0;
        Reading before = null;
        for (Reading r : settle) {
            if (before != null) {
                long span = Math.min(GAP, r.time - before.time);
                spans.merge(Math.round(before.value / STEP), span, Long::sum);
                seen += span;
            }
            before = r;
        }
        if (seen < SETTLE_SEEN) {
            return;
        }
        long now = Math.round(shown / STEP);
        long best = now;
        for (Map.Entry<Long, Long> e : spans.entrySet()) {
            if (e.getValue() > spans.getOrDefault(best, 0L)) {
                best = e.getKey();
            }
        }
        if (best != now && (best < now || !settleDown) && Math.abs(best - now) <= SETTLE_MAX
                && spans.get(best) >= SETTLE_RATIO * spans.getOrDefault(now, 0L)) {
            shown = best * STEP;
            settleDone = settleRun;
            endSettle();
        }
    }

    private void endSettle() {
        settleSince = 0;
        settle.clear();
    }

    private void endCalibration() {
        calibrateUntil = 0;
        marks.clear();
    }

    private void startSettle() {
        settleSince = lastTime;
        settleRun = lastTime;
        settleDown = false;
        settle.clear();
    }

    /** Terminó una marcha que no llegó a contar nada: se comprueba igual, sin perder lo que ya se llevaba visto. */
    private void settleShortRun() {
        if (settleSince == 0) {
            settleSince = runEnd;
            settleRun = runEnd;
            settleDown = true;
        } else {
            settleSince = Math.max(settleSince, runEnd - CALIBRATE);
            if (settleDown) {
                settleRun = runEnd;
            }
        }
    }

    private void begin(long time) {
        endCalibration();
        changing = true;
        ref = level;
        refTime = levelTime;
        refSlope = 0;
        if (engine(time)) {
            // consumo: recta con lo de esta marcha antes del cambio (sin los últimos 6 min, que ya pueden traerlo)
            long from = Math.max(segmentStart, Math.max(time - KEEP, runStart != null ? runStart : 0));
            List<Reading> before = points(from, time - 6 * MINUTE);
            if (before.size() >= 5) {
                double[] line = fit(before);
                refSlope = Math.min(0, line[0]);
                ref = line[1];
                refTime = before.get(before.size() - 1).time;
            }
        }
        changeRunRef = runStart != null ? runRef : ref;
        changeRunCounted = runStart != null ? runCounted : 0;
        shownBefore = shown;
        changeStart = time;
        changeEngine = engine(time);
        quietSince = null;
        runStart = null;
        runQuiet = null;
        episode++;
    }

    private void changeStep(long time, DoubleUnaryOperator liters) {
        // lo que marca ahora (la del medio de las últimas 3), para el aviso antes de que termine
        List<Double> last3 = new ArrayList<>();
        Iterator<Reading> it = buffer.descendingIterator();
        while (it.hasNext() && last3.size() < 3) {
            last3.add(it.next().value);
        }
        double[] sorted = last3.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        live = engine(time) ? null : sorted[sorted.length / 2];

        List<Reading> a = points(time - 5 * MINUTE, time);
        List<Reading> b = points(time - 10 * MINUTE, time - 5 * MINUTE);
        if (a.size() < 3 || b.size() < 3) {
            return;
        }
        boolean still;
        if (refSlope != 0) {
            still = Math.abs(fit(a)[1] - fit(b)[1] - refSlope * 5 * MINUTE) / STEP < SETTLE * 1.5;
        } else {
            still = Math.abs(mean(a) - mean(b)) / STEP < SETTLE;
        }
        if (!still) {
            quietSince = null;
            return;
        }
        if (quietSince == null) {
            quietSince = time - 5 * MINUTE;
            return;
        }
        if (time - quietSince < QUIET) {
            return;
        }
        List<Reading> quiet = points(quietSince, time);
        double after = refSlope != 0 ? fit(quiet)[1] : mean(quiet);
        double refEnd = ref + refSlope * (time - refTime);
        double size = Math.abs(after - refEnd) / STEP;
        boolean ok = size >= MIN_EVENT + (fromGap ? gapAllow : 0);
        if (ok && size < SMALL && !fromGap && sharp(after - refEnd) < SHARP) {
            ok = false;     // cambio chico y lento: es temperatura
        }
        if (ok) {
            // pasos enteros del sensor, medidos contra el nivel de justo antes: la temperatura de horas atrás no
            // entra en la cuenta, y lo mostrado sigue siendo un valor de la escala del sensor
            long steps = Math.round((after - refEnd) / STEP);
            if (changeEngine || engine(time)) {
                // con el motor encendido: lo que gastó desde que arrancó y todavía no se contó es consumo
                long used = Math.max(0, Math.round((changeRunRef - refEnd) / STEP) - changeRunCounted);
                double marked = shownBefore + (steps - used) * STEP;
                double loadedLiters = steps > 0
                        ? liters.applyAsDouble(shownBefore + steps * STEP) - liters.applyAsDouble(shownBefore) : 0;
                double total = liters.applyAsDouble(marked) - liters.applyAsDouble(shownBefore);
                if (!Double.isNaN(loadedLiters) && !Double.isNaN(total)) {
                    loaded += loadedLiters;
                    spent += loadedLiters - total;
                    startSettle();
                    shown = marked;
                }
            } else {
                double marked = shownBefore + steps * STEP;
                count(shownBefore, marked, liters, false);
                shown = marked;
            }
        }
        changing = false;
        live = null;
        fromGap = false;
        level = after;
        levelTime = time;
        segmentStart = quietSince;
        if (engine(time)) {
            runStart = time;        // sigue en marcha: el consumo se mide desde aquí
            runRef = after;
            runLow = after;
            runCounted = 0;
        }
    }

    /** Lleva lo gastado en la marcha actual hasta {@code steps} pasos (nunca lo devuelve). */
    private void countRun(long steps, DoubleUnaryOperator liters) {
        if (steps > runCounted) {
            double marked = shown - (steps - runCounted) * STEP;
            count(shown, marked, liters, true);
            shown = marked;
            runCounted = steps;
        }
    }

    private void count(double from, double to, DoubleUnaryOperator liters, boolean running) {
        double before = liters.applyAsDouble(from);
        double after = liters.applyAsDouble(to);
        if (Double.isNaN(before) || Double.isNaN(after)) {
            return;
        }
        double change = after - before;
        endCalibration();
        startSettle();
        if (change > 0) {
            loaded += change;
        } else if (running) {
            spent += -change;
        } else {
            lost += -change;
        }
    }

    /** El salto más grande entre dos ventanas seguidas de 10 min, como parte del cambio total. */
    private double sharp(double span) {
        List<Reading> list = points(changeStart - 90 * MINUTE, quietSince + 10 * MINUTE);
        long[] times = new long[list.size()];
        double[] acc = new double[list.size() + 1];
        for (int i = 0; i < list.size(); i++) {
            times[i] = list.get(i).time;
            acc[i + 1] = acc[i] + list.get(i).value;
        }
        double best = 0;
        for (long t : times) {
            int a0 = upper(times, t - 10 * MINUTE);
            int a1 = upper(times, t);
            int b1 = upper(times, t + 10 * MINUTE);
            if (a1 - a0 >= 4 && b1 - a1 >= 4) {
                double ma = (acc[a1] - acc[a0]) / (a1 - a0);
                double mb = (acc[b1] - acc[a1]) / (b1 - a1);
                best = Math.max(best, (mb - ma - refSlope * 10 * MINUTE) / span);
            }
        }
        return best;
    }

    /** Cuántos tiempos son {@code <= t}. */
    private static int upper(long[] times, long t) {
        int i = Arrays.binarySearch(times, t);
        if (i >= 0) {
            while (i + 1 < times.length && times[i + 1] == t) {
                i++;
            }
            return i + 1;
        }
        return -i - 1;
    }

}
