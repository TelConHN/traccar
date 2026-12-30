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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.helper.model.PositionUtil;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.Storage;

import jakarta.inject.Inject;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleUnaryOperator;
import java.util.stream.Stream;

/**
 * Litros de un sensor de combustible por altura (UL212N y similares), con la calibración que hace el panel admin.
 *
 * <p>El sensor solo mide la altura del líquido y la entrega como voltaje en una entrada analógica del GPS. El admin
 * calcula, una vez por tanque, la curva altura → litros (por la forma y medidas del tanque, o por una tabla de
 * llenado) y la deja en estos atributos del dispositivo:
 * <ul>
 * <li>{@code fuelSensorInput}: atributo de la posición con el voltaje (en el VT200L, AD1 llega como {@code adc2});
 * <li>{@code fuelSensorScale}, {@code fuelSensorOffset}: altura en cm = voltaje × escala + ajuste;
 * <li>{@code fuelSensorDeadZone}: por debajo de esta altura el sensor no mide (cm);
 * <li>{@code fuelSensorCurve}: la curva, "cm:litros,cm:litros,..." de menor a mayor altura.
 * </ul>
 *
 * <p>El voltaje que se usa sale de {@link FuelLevelFilter}: siempre uno que el sensor marcó, sin el vaivén entre dos
 * pasos ni lo que mueve la temperatura, y que solo cambia con una carga, una pérdida o el consumo.
 *
 * <p>Deja en la posición {@code fuel} (litros) y {@code fuelLevel} (%), de donde los leen la app, el historial y los
 * avisos; los contadores {@code fuelLoaded}, {@code fuelSpent} y {@code fuelLost} (litros acumulados, como un
 * odómetro: el informe resta el del final del día menos el del inicio); mientras hay un cambio en curso,
 * {@code fuelChange} (litros desde antes del cambio) y {@code fuelEpisode}, para avisar una vez por cambio; y el
 * estado del filtro ({@code fuelSensorLevel}, {@code fuelSensorShown}), con el que sigue igual tras un reinicio.
 * Con {@code fuelPerHour} (litros por hora, lo pone el admin) lleva también {@code fuelRate}, el consumo por hora ya
 * corregido con lo que bajó el sensor ({@link FuelRate}); el informe lo usa para los usos cortos.
 * Por debajo de la zona muerta o del primer punto de la curva no se escribe nada: no se inventa un valor.
 */
public class FuelSensorHandler extends BasePositionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(FuelSensorHandler.class);

    public static final String ATTRIBUTE_INPUT = "fuelSensorInput";
    public static final String ATTRIBUTE_SCALE = "fuelSensorScale";
    public static final String ATTRIBUTE_OFFSET = "fuelSensorOffset";
    public static final String ATTRIBUTE_DEAD_ZONE = "fuelSensorDeadZone";
    public static final String ATTRIBUTE_CURVE = "fuelSensorCurve";

    /** Litros por hora trabajando, puestos por Telcon. */
    public static final String ATTRIBUTE_PER_HOUR = "fuelPerHour";

    public static final String KEY_LOADED = "fuelLoaded";
    public static final String KEY_SPENT = "fuelSpent";
    public static final String KEY_LOST = "fuelLost";
    public static final String KEY_CHANGE = "fuelChange";
    public static final String KEY_EPISODE = "fuelEpisode";
    public static final String KEY_RATE = "fuelRate";
    static final String KEY_RATE_STATE = "fuelRateState";
    static final String KEY_LEVEL = "fuelSensorLevel";
    static final String KEY_SHOWN = "fuelSensorShown";
    static final String KEY_CALIBRATING = "fuelSensorCalibrating";
    static final String KEY_SETTLE = "fuelSensorSettle";
    static final String KEY_SETTLE_RUN = "fuelSensorSettleRun";
    static final String KEY_SETTLE_DOWN = "fuelSensorSettleDown";
    /** Hora del consumo o la carga que el último ajuste vino a completar: a ese día se lo suma el informe. */
    public static final String KEY_SETTLED = "fuelSettled";

    /** Cuánto de atrás se lee para arrancar un filtro sin estado: un ciclo de temperatura completo. */
    static final long HISTORY = 24 * 3_600_000L;

    private final CacheManager cacheManager;
    private final Storage storage;
    private final Map<Long, FuelLevelFilter> filters = new ConcurrentHashMap<>();
    private final Map<Long, FuelRate> rates = new ConcurrentHashMap<>();
    private final Map<Long, Curve> curves = new ConcurrentHashMap<>();

    static final class Curve {
        private final String source;
        private final double[] heights;
        private final double[] liters;

        Curve(String source, double[] heights, double[] liters) {
            this.source = source;
            this.heights = heights;
            this.liters = liters;
        }

        static Curve parse(String source) {
            String[] pairs = source.split(",");
            double[] heights = new double[pairs.length];
            double[] liters = new double[pairs.length];
            for (int i = 0; i < pairs.length; i++) {
                String[] pair = pairs[i].trim().split(":");
                heights[i] = Double.parseDouble(pair[0]);
                liters[i] = Double.parseDouble(pair[1]);
                if (i > 0 && heights[i] <= heights[i - 1]) {
                    throw new IllegalArgumentException("heights must increase");
                }
            }
            if (pairs.length < 2) {
                throw new IllegalArgumentException("at least two points");
            }
            return new Curve(source, heights, liters);
        }

        double capacity() {
            return liters[liters.length - 1];
        }

        /** Litros a la altura h, o NaN por debajo del primer punto. */
        double liters(double h) {
            if (h < heights[0]) {
                return Double.NaN;
            }
            int last = heights.length - 1;
            if (h >= heights[last]) {
                return liters[last];
            }
            int i = Arrays.binarySearch(heights, h);
            if (i >= 0) {
                return liters[i];
            }
            int b = -i - 1;
            int a = b - 1;
            return liters[a] + (liters[b] - liters[a]) * (h - heights[a]) / (heights[b] - heights[a]);
        }
    }

    /** Capacidad del tanque según la calibración, o 0 si la unidad no está calibrada. */
    public static double capacity(Device device) {
        Curve curve = parse(device);
        return curve != null ? curve.capacity() : 0;
    }

    /** Litros que vale un escalón del sensor con el tanque en {@code liters}, o 0 si no se sabe. */
    public static double step(Device device, double liters) {
        Curve curve = parse(device);
        if (curve == null) {
            return 0;
        }
        double height = FuelLevelFilter.STEP * device.getDouble(ATTRIBUTE_SCALE, 50);
        for (int i = 1; i < curve.heights.length; i++) {
            if (liters <= curve.liters[i] || i == curve.heights.length - 1) {
                return height * (curve.liters[i] - curve.liters[i - 1]) / (curve.heights[i] - curve.heights[i - 1]);
            }
        }
        return 0;
    }

    private static Curve parse(Device device) {
        String source = device.getString(ATTRIBUTE_CURVE);
        if (source == null || source.isBlank()) {
            return null;
        }
        try {
            return Curve.parse(source);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Inject
    public FuelSensorHandler(CacheManager cacheManager, Storage storage) {
        this.cacheManager = cacheManager;
        this.storage = storage;
    }

    private Curve curve(long deviceId, String source) {
        Curve cached = curves.get(deviceId);
        if (cached != null && cached.source.equals(source)) {
            return cached;
        }
        try {
            Curve parsed = Curve.parse(source);
            curves.put(deviceId, parsed);
            return parsed;
        } catch (RuntimeException e) {
            LOGGER.warn("Device {}: invalid {}", deviceId, ATTRIBUTE_CURVE, e);
            curves.remove(deviceId);
            return null;
        }
    }

    /**
     * El filtro de la unidad. Tras un reinicio sigue con lo que quedó en su última posición. Si no hay nada
     * guardado, o el filtro todavía se estaba ajustando (eso no se guarda), se arma leyendo las lecturas de
     * las últimas 24 h: así el valor mostrado es desde el principio el que el sensor más marcó, y no el de los
     * primeros minutos. Los contadores siguen donde iban.
     */
    private FuelLevelFilter filter(long deviceId, long now, String input, DoubleUnaryOperator liters) {
        return filters.computeIfAbsent(deviceId, id -> {
            Position last = cacheManager.getPosition(id);
            boolean saved = last != null && last.hasAttribute(KEY_LEVEL) && last.hasAttribute(KEY_SHOWN)
                    && last.getFixTime() != null;
            if (saved && last.hasAttribute(KEY_CALIBRATING) && !last.getBoolean(KEY_CALIBRATING)) {
                FuelLevelFilter resumed = new FuelLevelFilter(new FuelLevelFilter.Saved(
                        last.getDouble(KEY_LEVEL), last.getDouble(KEY_SHOWN), last.getDouble(KEY_LOADED),
                        last.getDouble(KEY_SPENT), last.getDouble(KEY_LOST), last.getFixTime().getTime(), false,
                        new FuelLevelFilter.Settle(last.getLong(KEY_SETTLE), last.getLong(KEY_SETTLE_RUN),
                                last.getBoolean(KEY_SETTLE_DOWN), last.getLong(KEY_SETTLED))));
                if (last.getLong(KEY_SETTLE) != 0) {
                    for (Position p : history(id, now)) {
                        if (p.hasAttribute(input)) {
                            resumed.settleReading(
                                    time(p), p.getDouble(input), p.getBoolean(Position.KEY_IGNITION));
                        }
                    }
                }
                return resumed;
            }
            FuelLevelFilter filter = new FuelLevelFilter();
            for (Position p : history(id, now)) {
                if (p.hasAttribute(input)) {
                    filter.add(time(p), p.getDouble(input), p.getBoolean(Position.KEY_IGNITION), liters);
                }
            }
            if (saved) {
                filter.keepCounters(last.getDouble(KEY_LOADED), last.getDouble(KEY_SPENT), last.getDouble(KEY_LOST));
            } else {
                filter.keepCounters(0, 0, 0);
            }
            return filter;
        });
    }

    /** El consumo por hora de la unidad; tras un reinicio sigue con lo que quedó en su última posición. */
    private FuelRate rate(long deviceId) {
        return rates.computeIfAbsent(deviceId, id -> {
            Position last = cacheManager.getPosition(id);
            return last != null && last.hasAttribute(KEY_RATE_STATE) ? FuelRate.restore(
                    last.getString(KEY_RATE_STATE), time(last), last.getBoolean(Position.KEY_IGNITION))
                    : new FuelRate();
        });
    }

    private void addRate(
            Position position, Device device, FuelRate rate, FuelLevelFilter.Saved past, FuelLevelFilter.Saved saved,
            DoubleUnaryOperator liters) {
        double spent = past != null ? saved.spent() - past.spent() : 0;
        double level = liters.applyAsDouble(saved.shown());
        double step = step(device, Double.isNaN(level) ? 0 : level);
        synchronized (rate) {
            if (past != null && saved.settle().done() != past.settle().done() && rate.isUse(saved.settle().done())) {
                // el escalón que faltaba medir de un consumo
                double late = liters.applyAsDouble(past.shown()) - level;
                spent += Double.isNaN(late) ? 0 : late;
            }
            rate.add(time(position), position.getBoolean(Position.KEY_IGNITION),
                    Math.max(0, device.getDouble(ATTRIBUTE_PER_HOUR)), spent, step);
            double current = rate.current(step);
            if (current > 0) {
                position.set(KEY_RATE, Math.round(current * 10) / 10.0);
            }
            position.set(KEY_RATE_STATE, rate.state());
        }
    }

    /** Las posiciones de las últimas 24 h, de la más vieja a la más nueva (vacío si no se pueden leer). */
    private List<Position> history(long deviceId, long now) {
        try (Stream<Position> stream = PositionUtil.getPositionsStream(
                storage, deviceId, new Date(now - HISTORY), new Date(now - 1), 0)) {
            return stream.sorted(Comparator.comparing(FuelSensorHandler::time)).toList();
        } catch (Exception e) {
            LOGGER.warn("Device {}: no se pudieron leer las lecturas de atrás", deviceId, e);
            return List.of();
        }
    }

    private static long time(Position position) {
        if (position.getFixTime() != null) {
            return position.getFixTime().getTime();
        }
        if (position.getDeviceTime() != null) {
            return position.getDeviceTime().getTime();
        }
        return position.getServerTime() != null ? position.getServerTime().getTime() : System.currentTimeMillis();
    }

    private static double round2(double value) {
        return Math.round(value * 100) / 100.0;
    }

    @Override
    public void onPosition(Position position, Callback callback) {
        Device device = cacheManager.getObject(Device.class, position.getDeviceId());
        String source = device != null ? device.getString(ATTRIBUTE_CURVE) : null;
        if (source == null || source.isBlank()) {
            filters.remove(position.getDeviceId());
            rates.remove(position.getDeviceId());
            callback.processed(false);
            return;
        }
        String input = device.getString(ATTRIBUTE_INPUT, "adc2");
        Curve curve = curve(position.getDeviceId(), source);
        if (curve == null || !position.hasAttribute(input)) {
            callback.processed(false);
            return;
        }

        double scale = device.getDouble(ATTRIBUTE_SCALE, 50);
        double offset = device.getDouble(ATTRIBUTE_OFFSET, 0);
        double deadZone = device.getDouble(ATTRIBUTE_DEAD_ZONE, 0);
        DoubleUnaryOperator liters = voltage -> {
            double height = voltage * scale + offset;
            return height >= deadZone ? curve.liters(height) : Double.NaN;
        };

        FuelLevelFilter filter = filter(position.getDeviceId(), time(position), input, liters);
        FuelRate rate = rate(position.getDeviceId());
        FuelLevelFilter.Saved past;
        FuelLevelFilter.Saved saved;
        Double shown;
        Double live;
        double before;
        long episode;
        synchronized (filter) {
            past = filter.saved();
            filter.add(time(position), position.getDouble(input),
                    position.getBoolean(Position.KEY_IGNITION), liters);
            saved = filter.saved();
            shown = filter.shown();
            live = filter.live();
            before = filter.shownBefore();
            episode = filter.episode();
        }

        if (shown != null) {
            double value = liters.applyAsDouble(shown);
            if (!Double.isNaN(value)) {
                position.set(Position.KEY_FUEL, round2(value));
                if (curve.capacity() > 0) {
                    position.set(Position.KEY_FUEL_LEVEL, (double) Math.round(value / curve.capacity() * 100));
                }
            }
        }
        if (saved != null) {
            position.set(KEY_LOADED, round2(saved.loaded()));
            position.set(KEY_SPENT, round2(saved.spent()));
            position.set(KEY_LOST, round2(saved.lost()));
            position.set(KEY_LEVEL, Math.round(saved.level() * 100000) / 100000.0);
            position.set(KEY_SHOWN, Math.round(saved.shown() * 100000) / 100000.0);
            position.set(KEY_CALIBRATING, saved.calibrating());
            FuelLevelFilter.Settle settle = saved.settle();
            if (settle.since() != 0) {
                position.set(KEY_SETTLE, settle.since());
                position.set(KEY_SETTLE_RUN, settle.run());
                position.set(KEY_SETTLE_DOWN, settle.down());
            }
            if (settle.done() != 0) {
                position.set(KEY_SETTLED, settle.done());
            }
            addRate(position, device, rate, past, saved, liters);
        }
        if (live != null) {
            double change = liters.applyAsDouble(live) - liters.applyAsDouble(before);
            if (!Double.isNaN(change)) {
                position.set(KEY_CHANGE, round2(change));
                position.set(KEY_EPISODE, episode);
            }
        }
        callback.processed(false);
    }

}
