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

import org.traccar.config.Keys;
import org.traccar.helper.model.AttributeUtil;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import jakarta.inject.Inject;

/**
 * Ignición por voltaje: para equipos donde el cable ACC no dice nada útil (un generador, un GPS sin cable de
 * llave), la ignición se saca del voltaje de alimentación que el GPS ya manda en cada reporte ({@code power}).
 *
 * <p>Se activa por dispositivo (o por grupo) con el atributo {@code ignitionByVoltage}; el umbral es
 * {@code ignitionVoltage}. Con el motor andando el alternador sube el voltaje por encima del de la batería sola;
 * es la misma idea del comando 716 modo 2 de iStartek (manual V2.3, que lo da solo para el VT300-L), pero aquí
 * vale para cualquier GPS que reporte {@code power}.
 *
 * <p>Para que no parpadee cuando el voltaje anda justo en el umbral, una vez encendido se apaga solo al bajar
 * {@link #HYSTERESIS} voltios por debajo del umbral (valor elegido por nosotros, no sale de ningún manual).
 * Si un reporte no trae {@code power}, se conserva la ignición del último reporte.
 *
 * <p>Corre antes de horas de motor, estacionamiento y eventos de encendido/apagado, que leen esta ignición.
 */
public class IgnitionVoltageHandler extends BasePositionHandler {

    static final double HYSTERESIS = 0.3;

    private final CacheManager cacheManager;

    @Inject
    public IgnitionVoltageHandler(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    @Override
    public void onPosition(Position position, Callback callback) {
        long deviceId = position.getDeviceId();
        if (cacheManager.getObject(Device.class, deviceId) != null
                && AttributeUtil.lookup(cacheManager, Keys.PROCESSING_IGNITION_BY_VOLTAGE, deviceId)) {
            Position last = cacheManager.getPosition(deviceId);
            boolean wasOn = last != null && last.getBoolean(Position.KEY_IGNITION);
            if (position.hasAttribute(Position.KEY_POWER)) {
                double power = position.getDouble(Position.KEY_POWER);
                double threshold = AttributeUtil.lookup(
                        cacheManager, Keys.PROCESSING_IGNITION_VOLTAGE, deviceId);
                position.set(Position.KEY_IGNITION,
                        power >= threshold || (wasOn && power >= threshold - HYSTERESIS));
            } else if (last != null && last.hasAttribute(Position.KEY_IGNITION)) {
                position.set(Position.KEY_IGNITION, wasOn);
            } else {
                position.removeAttribute(Position.KEY_IGNITION);
            }
        }
        callback.processed(false);
    }

}
