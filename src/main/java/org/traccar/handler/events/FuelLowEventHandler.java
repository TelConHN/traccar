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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Combustible bajo: Traccar avisa de cargas y de caídas bruscas (FuelEventHandler), pero no de un tanque que se va
// quedando vacío. Aquí se mira el porcentaje del tanque (fuelLevel, lo escribe FuelSensorHandler al calibrar).
//  - Avisa con dos reportes seguidos bajo el umbral: una sola lectura baja puede ser una ola en el tanque.
//  - Una sola vez por episodio. Vuelve a avisar después de una carga: cuando el tanque sube REARM_MARGIN puntos
//    sobre el umbral. Sin ese margen, un nivel que oscila en el umbral repetiría el aviso.
//  - Solo se arma después de ver el tanque en el umbral o más desde que arrancó el servidor. Así un reinicio no
//    repite el aviso de un tanque que ya estaba bajo. Lo mismo hace VoltageEventHandler con la batería.
@Singleton
public class FuelLowEventHandler extends BasePositionEventHandler {

    public static final String ALARM_LOW_FUEL = "lowFuel";

    // Puntos de porcentaje sobre el umbral para dar el tanque por cargado (elegido por nosotros, sin manual).
    static final double REARM_MARGIN = 5.0;

    private static final class State {
        private int lowCount;
        private boolean alerted;
    }

    private final Map<Long, State> states = new ConcurrentHashMap<>();

    @Inject
    public FuelLowEventHandler(CacheManager cacheManager) {
        super(cacheManager);
    }

    @Override
    protected void onPosition(Position position, Position lastPosition, Callback callback) {
        long deviceId = position.getDeviceId();
        if (cacheManager.getObject(Device.class, deviceId) == null
                || !position.hasAttribute(Position.KEY_FUEL_LEVEL)) {
            return;
        }
        double threshold = AttributeUtil.lookup(cacheManager, Keys.EVENT_FUEL_LOW_THRESHOLD, deviceId);
        if (threshold <= 0) {
            states.remove(deviceId);
            return;
        }

        double level = position.getDouble(Position.KEY_FUEL_LEVEL);
        State state = states.get(deviceId);
        if (state == null) {
            if (level >= threshold) {
                states.put(deviceId, new State());
            }
            return;
        }

        if (level < threshold) {
            state.lowCount += 1;
            if (!state.alerted && state.lowCount >= 2) {
                state.alerted = true;
                Event event = new Event(Event.TYPE_ALARM, position);
                event.set(Position.KEY_ALARM, ALARM_LOW_FUEL);
                event.set(Position.KEY_FUEL_LEVEL, Math.round(level * 10) / 10.0);
                if (position.hasAttribute(Position.KEY_FUEL)) {
                    event.set(Position.KEY_FUEL, Math.round(position.getDouble(Position.KEY_FUEL) * 10) / 10.0);
                }
                event.set("threshold", threshold);
                callback.eventDetected(event);
            }
            return;
        }

        state.lowCount = 0;
        if (state.alerted && level >= threshold + REARM_MARGIN) {
            state.alerted = false;
        }
    }

}
