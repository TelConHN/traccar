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

import org.traccar.config.ConfigKey;
import org.traccar.config.Keys;
import org.traccar.helper.model.AttributeUtil;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Avisos de batería que Telcon activa por unidad desde el admin (Servicios → Notificaciones batería):
//  - vehicleBatteryLow: la batería del vehículo (power) baja de vehicleBatteryThreshold.
//  - gpsBatteryLow: la batería interna del GPS baja de gpsBatteryLevelThreshold (%, batteryLevel) o, si el
//    equipo solo manda voltaje, de gpsBatteryThreshold (V, battery).
// Van aparte de lowVoltage (VoltageEventHandler): aquel usa un límite general para toda la flota y ya tiene
// sus notificaciones; con el mismo nombre, al cliente le llegaría doble.
//  - Avisa si sigue baja CONFIRM_MS después del primer reporte bajo: el arranque hunde el voltaje unos segundos.
//  - Una vez por caída: vuelve a avisar después de estar RECOVERY_MS sobre el límite más un margen.
//  - Solo después de haberla visto bien desde que arrancó el servidor: un reinicio no repite los avisos.
// Los tiempos y márgenes son elegidos por nosotros, no salen de ningún manual.
@Singleton
public class BatteryLowEventHandler extends BasePositionEventHandler {

    public static final String ALARM_VEHICLE = "vehicleBatteryLow";
    public static final String ALARM_GPS = "gpsBatteryLow";

    static final long CONFIRM_MS = 60 * 1000;
    static final long RECOVERY_MS = 10 * 60 * 1000;
    // Por debajo de esto no es batería baja sino alimentación cortada, que tiene su propia alarma.
    private static final double DISCONNECTED_VOLTAGE = 1.0;

    private static final class State {
        private Date lowSince;
        private Date recoveredSince;
        private boolean alerted;
    }

    private final Map<String, State> states = new ConcurrentHashMap<>();

    @Inject
    public BatteryLowEventHandler(CacheManager cacheManager) {
        super(cacheManager);
    }

    @Override
    protected void onPosition(Position position, Position lastPosition, Callback callback) {
        if (cacheManager.getObject(Device.class, position.getDeviceId()) == null) {
            return;
        }
        if (position.getDouble(Position.KEY_POWER) >= DISCONNECTED_VOLTAGE) {
            check(position, Position.KEY_POWER, Keys.EVENT_VEHICLE_BATTERY_THRESHOLD, 0.5, ALARM_VEHICLE, callback);
        }
        check(position, Position.KEY_BATTERY_LEVEL, Keys.EVENT_GPS_BATTERY_LEVEL_THRESHOLD, 5, ALARM_GPS, callback);
        check(position, Position.KEY_BATTERY, Keys.EVENT_GPS_BATTERY_THRESHOLD, 0.1, ALARM_GPS, callback);
    }

    private void check(
            Position position, String attribute, ConfigKey<Double> key, double margin, String alarm,
            Callback callback) {

        String stateKey = position.getDeviceId() + attribute;
        double threshold = AttributeUtil.lookup(cacheManager, key, position.getDeviceId());
        if (threshold <= 0) {
            states.remove(stateKey);
            return;
        }
        if (!position.hasAttribute(attribute)) {
            return;
        }

        double value = position.getDouble(attribute);
        Date time = position.getFixTime();
        State state = states.get(stateKey);
        if (state == null) {
            if (value >= threshold) {
                states.put(stateKey, new State());
            }
            return;
        }

        if (value < threshold) {
            state.recoveredSince = null;
            if (state.lowSince == null) {
                state.lowSince = time;
            } else if (!state.alerted && time.getTime() - state.lowSince.getTime() >= CONFIRM_MS) {
                state.alerted = true;
                Event event = new Event(Event.TYPE_ALARM, position);
                event.set(Position.KEY_ALARM, alarm);
                event.set(attribute, Math.round(value * 100) / 100.0);
                event.set("threshold", threshold);
                callback.eventDetected(event);
            }
            return;
        }

        state.lowSince = null;
        if (value < threshold + margin) {
            state.recoveredSince = null;
            return;
        }
        if (state.recoveredSince == null) {
            state.recoveredSince = time;
        }
        if (time.getTime() - state.recoveredSince.getTime() >= RECOVERY_MS) {
            state.alerted = false;
        }
    }

}
