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
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cuánto lleva parado el vehículo, guardado en cada trama ({@code stoppedTime}, en milisegundos). Estacionado es
 * con el motor apagado: ahí el GPS puede «caminar» y marcar movimiento, así que no se le hace caso. Con el motor
 * encendido y quieto es una cuenta aparte (detenido), que empieza de cero. En marcha no se guarda nada.
 *
 * <p>Si el equipo no manda ignición, estacionado es no tener movimiento. El estado vive en memoria; al arrancar
 * sale de la última trama y, si esa todavía no traía el tiempo, del último evento de apagado o parada.
 */
public class StoppedTimeHandler extends BasePositionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(StoppedTimeHandler.class);

    public static final String KEY_STOPPED_TIME = "stoppedTime";

    enum Status { MOVING, IDLE, PARKED }

    private static final class State {
        private Status status;
        private boolean ignitionKnown;
        private long since;
        private long lastTime;
    }

    private final CacheManager cacheManager;
    private final Storage storage;
    private final Map<Long, State> states = new ConcurrentHashMap<>();

    @Inject
    public StoppedTimeHandler(CacheManager cacheManager, Storage storage) {
        this.cacheManager = cacheManager;
        this.storage = storage;
    }

    private static Status status(Position position) {
        boolean motion = position.getBoolean(Position.KEY_MOTION);
        if (position.hasAttribute(Position.KEY_IGNITION)) {
            if (!position.getBoolean(Position.KEY_IGNITION)) {
                return Status.PARKED;
            }
            return motion ? Status.MOVING : Status.IDLE;
        }
        return motion ? Status.MOVING : Status.PARKED;
    }

    private static long time(Position position) {
        Date time = position.getDeviceTime() != null ? position.getDeviceTime() : position.getFixTime();
        return time != null ? time.getTime() : 0;
    }

    private State createState(long deviceId) {
        State state = new State();
        Position last = cacheManager.getPosition(deviceId);
        if (last != null) {
            state.status = status(last);
            state.ignitionKnown = last.hasAttribute(Position.KEY_IGNITION);
            state.lastTime = time(last);
            state.since = state.lastTime;
            if (last.hasAttribute(KEY_STOPPED_TIME)) {
                state.since -= last.getLong(KEY_STOPPED_TIME);
            } else if (state.status == Status.PARKED) {
                state.since = parkedSince(deviceId, state);
            }
        }
        return state;
    }

    private long parkedSince(long deviceId, State state) {
        try {
            Event event = storage.getObject(Event.class, new Request(
                    new Columns.All(),
                    new Condition.And(
                            new Condition.Equals("deviceId", deviceId),
                            new Condition.Equals("type",
                                    state.ignitionKnown ? Event.TYPE_IGNITION_OFF : Event.TYPE_DEVICE_STOPPED)),
                    new Order("eventTime", true, 1)));
            if (event != null && event.getEventTime() != null) {
                return Math.min(event.getEventTime().getTime(), state.lastTime);
            }
        } catch (StorageException e) {
            LOGGER.warn("Stopped time history error for device {}", deviceId, e);
        }
        return state.lastTime;
    }

    @Override
    public void onPosition(Position position, Callback callback) {
        process(states.computeIfAbsent(position.getDeviceId(), this::createState), position);
        callback.processed(false);
    }

    private void process(State state, Position position) {
        long time = time(position);
        if (time < state.lastTime) {
            return; // trama atrasada: no dice cómo está ahora
        }
        // Las respuestas a comandos y los latidos repiten la última ubicación sin decir la ignición: no
        // cambian el estado, pero llevan el tiempo para que no se pierda de la pantalla.
        boolean partial = position.getOutdated()
                || state.ignitionKnown && !position.hasAttribute(Position.KEY_IGNITION);
        if (!partial || state.status == null) {
            Status status = status(position);
            if (status != state.status) {
                state.status = status;
                state.since = time;
            }
            state.ignitionKnown = position.hasAttribute(Position.KEY_IGNITION);
        }
        state.lastTime = time;
        if (state.status != Status.MOVING) {
            position.set(KEY_STOPPED_TIME, time - state.since);
        }
    }

}
