/*
 * Copyright 2017 - 2024 Anton Tananaev (anton@traccar.org)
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
import org.traccar.handler.FuelSensorHandler;
import org.traccar.helper.model.AttributeUtil;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import jakarta.inject.Inject;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class FuelEventHandler extends BasePositionEventHandler {

    // Unidades calibradas en el admin (FuelSensorHandler): el último cambio del que ya se avisó.
    private final Map<Long, Long> notified = new ConcurrentHashMap<>();

    @Inject
    public FuelEventHandler(CacheManager cacheManager) {
        super(cacheManager);
    }

    @Override
    protected void onPosition(Position position, Position lastPosition, Callback callback) {

        Device device = cacheManager.getObject(Device.class, position.getDeviceId());
        if (device == null) {
            return;
        }

        // Calibradas en el admin: FuelSensorHandler ya separó el ruido y la temperatura de las cargas y pérdidas
        // reales, y deja en fuelChange cuánto lleva el cambio en curso. Se avisa una vez por cambio, cuando pasa el
        // umbral, aunque el cambio siga (un robo lento avisa al llegar a los litros fijados, no al terminar).
        if (device.hasAttribute(FuelSensorHandler.ATTRIBUTE_CURVE)) {
            if (position.hasAttribute(FuelSensorHandler.KEY_EPISODE)
                    && position.hasAttribute(FuelSensorHandler.KEY_CHANGE)) {
                long episode = position.getLong(FuelSensorHandler.KEY_EPISODE);
                double change = position.getDouble(FuelSensorHandler.KEY_CHANGE);
                Long done = notified.get(position.getDeviceId());
                if (done == null || done != episode) {
                    String type = change > 0 ? Event.TYPE_DEVICE_FUEL_INCREASE : Event.TYPE_DEVICE_FUEL_DROP;
                    double threshold = AttributeUtil.lookup(cacheManager, change > 0
                            ? Keys.EVENT_FUEL_INCREASE_THRESHOLD : Keys.EVENT_FUEL_DROP_THRESHOLD,
                            position.getDeviceId());
                    if (threshold > 0 && Math.abs(change) >= threshold) {
                        notified.put(position.getDeviceId(), episode);
                        // mientras dura el cambio, fuel sigue siendo lo de antes; lo nuevo es lo que marca ahora
                        double before = position.getDouble(Position.KEY_FUEL);
                        Event event = new Event(type, position);
                        event.set("before", before);
                        event.set("after", Math.round((before + change) * 100) / 100.0);
                        callback.eventDetected(event);
                    }
                }
            }
            return;
        }

        if (position.hasAttribute(Position.KEY_FUEL)) {
            if (lastPosition != null && lastPosition.hasAttribute(Position.KEY_FUEL)) {
                double before = lastPosition.getDouble(Position.KEY_FUEL);
                double after = position.getDouble(Position.KEY_FUEL);
                double change = after - before;

                if (change > 0) {
                    double threshold = AttributeUtil.lookup(
                            cacheManager, Keys.EVENT_FUEL_INCREASE_THRESHOLD, position.getDeviceId());
                    if (threshold > 0 && change >= threshold) {
                        Event event = new Event(Event.TYPE_DEVICE_FUEL_INCREASE, position);
                        event.set("before", before);
                        event.set("after", after);
                        callback.eventDetected(event);
                    }
                } else if (change < 0) {
                    double threshold = AttributeUtil.lookup(
                            cacheManager, Keys.EVENT_FUEL_DROP_THRESHOLD, position.getDeviceId());
                    if (threshold > 0 && Math.abs(change) >= threshold) {
                        Event event = new Event(Event.TYPE_DEVICE_FUEL_DROP, position);
                        event.set("before", before);
                        event.set("after", after);
                        callback.eventDetected(event);
                    }
                }
            }
        }
    }

}
