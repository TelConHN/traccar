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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.Storage;

import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class StoppedTimeHandlerTest {

    private static final long START = 1_765_000_000_000L;
    private static final long MINUTE = 60_000;

    private CacheManager cacheManager;
    private Storage storage;
    private StoppedTimeHandler handler;

    @BeforeEach
    public void setUp() {
        cacheManager = mock(CacheManager.class);
        storage = mock(Storage.class);
        handler = new StoppedTimeHandler(cacheManager, storage);
    }

    private Position position(long minute, Boolean ignition, boolean motion) {
        Position position = new Position("startek");
        position.setDeviceId(1);
        position.setTime(new Date(START + minute * MINUTE));
        position.set(Position.KEY_IGNITION, ignition);
        position.set(Position.KEY_MOTION, motion);
        return position;
    }

    private Position process(Position position) {
        handler.onPosition(position, filtered -> { });
        return position;
    }

    private void assertMinutes(long expected, Position position) {
        assertEquals(expected * MINUTE, position.getLong(StoppedTimeHandler.KEY_STOPPED_TIME));
    }

    @Test
    public void testParkedIgnoresDrift() {
        assertFalse(process(position(0, true, true)).hasAttribute(StoppedTimeHandler.KEY_STOPPED_TIME));
        assertMinutes(0, process(position(1, true, false)));
        assertMinutes(4, process(position(5, true, false)));
        assertMinutes(0, process(position(6, false, false)));
        assertMinutes(30, process(position(36, false, true)));
        assertFalse(process(position(40, true, true)).hasAttribute(StoppedTimeHandler.KEY_STOPPED_TIME));
    }

    @Test
    public void testPartialAndLateFrames() {
        process(position(0, true, true));
        process(position(10, false, false));
        assertMinutes(5, process(position(15, null, true)));
        assertFalse(process(position(5, true, true)).hasAttribute(StoppedTimeHandler.KEY_STOPPED_TIME));
        assertMinutes(20, process(position(30, false, false)));
    }

    @Test
    public void testWithoutIgnition() {
        process(position(0, null, true));
        assertMinutes(0, process(position(1, null, false)));
        assertMinutes(9, process(position(10, null, false)));
        assertFalse(process(position(11, null, true)).hasAttribute(StoppedTimeHandler.KEY_STOPPED_TIME));
    }

    @Test
    public void testRestart() {
        Position last = position(60, false, false);
        last.set(StoppedTimeHandler.KEY_STOPPED_TIME, 50 * MINUTE);
        when(cacheManager.getPosition(1)).thenReturn(last);
        assertMinutes(55, process(position(65, false, false)));
    }

    @Test
    public void testFirstTimeUsesLastIgnitionOff() throws Exception {
        when(cacheManager.getPosition(1)).thenReturn(position(60, false, false));
        Event event = new Event(Event.TYPE_IGNITION_OFF, 1);
        event.setEventTime(new Date(START + 10 * MINUTE));
        when(storage.getObject(eq(Event.class), any())).thenReturn(event);
        assertMinutes(55, process(position(65, false, false)));
    }

}
