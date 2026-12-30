/*
 * Copyright 2026 TelConHN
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
package org.traccar.handler.events;

import org.traccar.config.Keys;
import org.traccar.helper.model.AttributeUtil;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Combustible bajo: Traccar avisa de cargas y de caídas bruscas (FuelEventHandler), pero no de un tanque que se va
// quedando vacío. Aquí se mira el porcentaje del tanque (fuelLevel, lo escribe FuelSensorHandler al calibrar).
//  - Puede haber varias rayas (fuelLowLevels, p. ej. "50,25,15"): cada una avisa por su cuenta. Con una sola basta
//    fuelLowThreshold, que es como se guardaba antes.
//  - Avisa con dos reportes seguidos bajo la raya: una sola lectura baja puede ser una ola en el tanque.
//  - Una sola vez por episodio y por raya. Vuelve a avisar después de una carga: cuando el tanque sube REARM_MARGIN
//    puntos sobre la raya. Sin ese margen, un nivel que oscila en la raya repetiría el aviso.
//  - Si en el mismo reporte cruza varias rayas (una caída grande), sale un solo aviso, el de la más baja.
//  - Una raya solo se arma después de ver el tanque en ella o más desde que arrancó el servidor. Así un reinicio no
//    repite el aviso de un tanque que ya estaba bajo. Lo mismo hace VoltageEventHandler con la batería.
@Singleton
public class FuelLowEventHandler extends BasePositionEventHandler {

    public static final String ALARM_LOW_FUEL = "lowFuel";

    // Puntos de porcentaje sobre la raya para dar el tanque por cargado (elegido por nosotros, sin manual).
    static final double REARM_MARGIN = 5.0;

    private static final class Level {
        private boolean armed;
        private int lowCount;
        private boolean alerted;
    }

    private static final class State {
        private final double[] thresholds;
        private final Level[] levels;

        private State(double[] thresholds) {
            this.thresholds = thresholds;
            this.levels = new Level[thresholds.length];
            for (int i = 0; i < levels.length; i++) {
                levels[i] = new Level();
            }
        }
    }

    private final Map<Long, State> states = new ConcurrentHashMap<>();

    @Inject
    public FuelLowEventHandler(CacheManager cacheManager) {
        super(cacheManager);
    }

    // Las rayas de mayor a menor, sin repetidas ni valores fuera de 0–100. Vacío = sin aviso.
    public static double[] parseLevels(String levels, double threshold) {
        String text = levels != null && !levels.isBlank() ? levels : String.valueOf(threshold);
        return Arrays.stream(text.split("[,; ]+"))
                .filter(s -> !s.isBlank())
                .mapToDouble(s -> {
                    try {
                        return Double.parseDouble(s.trim());
                    } catch (NumberFormatException e) {
                        return 0;
                    }
                })
                .filter(v -> v > 0 && v < 100)
                .boxed().distinct().sorted((a, b) -> Double.compare(b, a))
                .mapToDouble(Double::doubleValue).toArray();
    }

    @Override
    protected void onPosition(Position position, Position lastPosition, Callback callback) {
        long deviceId = position.getDeviceId();
        if (cacheManager.getObject(Device.class, deviceId) == null
                || !position.hasAttribute(Position.KEY_FUEL_LEVEL)) {
            return;
        }
        double[] thresholds = parseLevels(
                AttributeUtil.lookup(cacheManager, Keys.EVENT_FUEL_LOW_LEVELS, deviceId),
                AttributeUtil.lookup(cacheManager, Keys.EVENT_FUEL_LOW_THRESHOLD, deviceId));
        if (thresholds.length == 0) {
            states.remove(deviceId);
            return;
        }
        State state = states.get(deviceId);
        if (state == null || !Arrays.equals(state.thresholds, thresholds)) {
            state = new State(thresholds);
            states.put(deviceId, state);
        }

        double level = position.getDouble(Position.KEY_FUEL_LEVEL);
        double crossed = 0;
        for (int i = 0; i < thresholds.length; i++) {
            double threshold = thresholds[i];
            Level item = state.levels[i];
            if (level >= threshold) {
                item.armed = true;
                item.lowCount = 0;
                if (item.alerted && level >= threshold + REARM_MARGIN) {
                    item.alerted = false;
                }
            } else if (item.armed) {
                item.lowCount += 1;
                if (!item.alerted && item.lowCount >= 2) {
                    item.alerted = true;
                    crossed = threshold; // de mayor a menor: queda la más baja
                }
            }
        }

        if (crossed > 0) {
            Event event = new Event(Event.TYPE_ALARM, position);
            event.set(Position.KEY_ALARM, ALARM_LOW_FUEL);
            event.set(Position.KEY_FUEL_LEVEL, Math.round(level * 10) / 10.0);
            if (position.hasAttribute(Position.KEY_FUEL)) {
                event.set(Position.KEY_FUEL, Math.round(position.getDouble(Position.KEY_FUEL) * 10) / 10.0);
            }
            event.set("threshold", crossed);
            callback.eventDetected(event);
        }
    }

}
