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
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import jakarta.inject.Inject;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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
 * <li>{@code fuelSensorMedian}: cuántas lecturas seguidas distintas hacen falta para cambiar el valor (ver abajo);
 * <li>{@code fuelSensorCurve}: la curva, "cm:litros,cm:litros,..." de menor a mayor altura.
 * </ul>
 *
 * <p>Confirmar antes de cambiar: la entrada analógica del GPS mide en pasos de 0.01 V, y con el nivel justo entre
 * dos pasos la lectura alterna entre ellos (en un tanque grande, un paso son más de 10 L). El voltaje que se usa
 * solo cambia cuando llegan {@code fuelSensorMedian} lecturas seguidas distintas de él, y entonces pasa a la mediana
 * de esas lecturas. Una lectura igual a la actual vuelve a empezar la cuenta. Así no salta entre dos valores ni por
 * una lectura suelta, y no se muestra nada que el sensor no haya medido. Con 1 cambia en cada lectura.
 *
 * <p>Aquí no hay fórmulas de tanques: solo el voltaje confirmado, altura e interpolación. Deja {@code fuel} (litros) y
 * {@code fuelLevel} (%) en la posición, de donde los leen la app, el historial, los reportes y FuelEventHandler.
 * Por debajo de la zona muerta o del primer punto de la curva no se escribe nada: no se inventa un valor. Por
 * encima del último punto queda el último (el tanque lleno conocido).
 *
 * <p>El voltaje confirmado vive en memoria: tras un reinicio arranca con la primera lectura que llega.
 */
public class FuelSensorHandler extends BasePositionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(FuelSensorHandler.class);

    public static final String ATTRIBUTE_INPUT = "fuelSensorInput";
    public static final String ATTRIBUTE_SCALE = "fuelSensorScale";
    public static final String ATTRIBUTE_OFFSET = "fuelSensorOffset";
    public static final String ATTRIBUTE_DEAD_ZONE = "fuelSensorDeadZone";
    public static final String ATTRIBUTE_MEDIAN = "fuelSensorMedian";
    public static final String ATTRIBUTE_CURVE = "fuelSensorCurve";

    static final int DEFAULT_MEDIAN = 6;
    static final int MAX_MEDIAN = 30;
    // Lecturas iguales: los voltajes llegan con dos decimales.
    static final double SAME_VOLTAGE = 0.0005;

    private final CacheManager cacheManager;
    private final Map<Long, Reading> readings = new ConcurrentHashMap<>();
    private final Map<Long, Curve> curves = new ConcurrentHashMap<>();

    /** El voltaje que se está usando y las lecturas seguidas que llegaron distintas de él. */
    static final class Reading {
        private Double confirmed;
        private final Deque<Double> pending = new ArrayDeque<>();

        /** Agrega una lectura y devuelve el voltaje confirmado. */
        synchronized double add(double value, int needed) {
            if (confirmed == null || Math.abs(value - confirmed) < SAME_VOLTAGE) {
                if (confirmed == null) {
                    confirmed = value;
                }
                pending.clear();
                return confirmed;
            }
            pending.addLast(value);
            if (pending.size() >= needed) {
                confirmed = median(pending);
                pending.clear();
            }
            return confirmed;
        }
    }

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

    @Inject
    public FuelSensorHandler(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    static double median(Deque<Double> values) {
        double[] sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        int k = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[k] : (sorted[k - 1] + sorted[k]) / 2;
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

    @Override
    public void onPosition(Position position, Callback callback) {
        Device device = cacheManager.getObject(Device.class, position.getDeviceId());
        String source = device != null ? device.getString(ATTRIBUTE_CURVE) : null;
        if (source == null || source.isBlank()) {
            readings.remove(position.getDeviceId());
            callback.processed(false);
            return;
        }
        String input = device.getString(ATTRIBUTE_INPUT, "adc2");
        Curve curve = curve(position.getDeviceId(), source);
        if (curve == null || !position.hasAttribute(input)) {
            callback.processed(false);
            return;
        }

        int needed = Math.max(1, Math.min(MAX_MEDIAN, device.getInteger(ATTRIBUTE_MEDIAN, DEFAULT_MEDIAN)));
        double voltage = readings.computeIfAbsent(position.getDeviceId(), id -> new Reading())
                .add(position.getDouble(input), needed);

        double height = voltage * device.getDouble(ATTRIBUTE_SCALE, 50) + device.getDouble(ATTRIBUTE_OFFSET, 0);
        if (height >= device.getDouble(ATTRIBUTE_DEAD_ZONE, 0)) {
            double liters = curve.liters(height);
            if (!Double.isNaN(liters)) {
                position.set(Position.KEY_FUEL, Math.round(liters * 100) / 100.0);
                if (curve.capacity() > 0) {
                    position.set(Position.KEY_FUEL_LEVEL, (double) Math.round(liters / curve.capacity() * 100));
                }
            }
        }
        callback.processed(false);
    }

}
