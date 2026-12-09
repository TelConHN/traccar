package org.traccar.handler.events;

import org.junit.jupiter.api.Test;
import org.traccar.BaseTest;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.session.cache.CacheManager;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class FuelLowEventHandlerTest extends BaseTest {

    private static Device device(double threshold) {
        Device device = new Device();
        device.setId(1);
        if (threshold > 0) {
            device.set("fuelLowThreshold", threshold);
        }
        return device;
    }

    private static FuelLowEventHandler handler(Device device) {
        CacheManager cacheManager = mock(CacheManager.class);
        when(cacheManager.getObject(Device.class, 1L)).thenReturn(device);
        when(cacheManager.getServer()).thenReturn(new Server());
        return new FuelLowEventHandler(cacheManager);
    }

    private static List<Event> feed(FuelLowEventHandler handler, double... levels) {
        List<Event> events = new ArrayList<>();
        for (double level : levels) {
            Position position = new Position();
            position.setDeviceId(1);
            position.set(Position.KEY_FUEL_LEVEL, level);
            position.set(Position.KEY_FUEL, level * 4);
            handler.analyzePosition(position, events::add);
        }
        return events;
    }

    @Test
    public void testAlertsOnceAfterTwoLowReports() {
        List<Event> events = feed(handler(device(15)), 40, 20, 14, 13, 12, 11, 10);
        assertEquals(1, events.size());
        Event event = events.get(0);
        assertEquals(FuelLowEventHandler.ALARM_LOW_FUEL, event.getString(Position.KEY_ALARM));
        assertEquals(13.0, event.getDouble(Position.KEY_FUEL_LEVEL));
        assertEquals(52.0, event.getDouble(Position.KEY_FUEL));
    }

    @Test
    public void testSingleLowReadingIsIgnored() {
        assertTrue(feed(handler(device(15)), 40, 14, 30, 14, 30).isEmpty());
    }

    @Test
    public void testAlertsAgainOnlyAfterRefuel() {
        FuelLowEventHandler handler = handler(device(15));
        assertEquals(1, feed(handler, 40, 14, 13).size());
        assertTrue(feed(handler, 16, 18, 14, 13).isEmpty()); // vaivén en el umbral: no repite
        assertEquals(1, feed(handler, 90, 14, 13).size()); // cargó: vuelve a avisar
    }

    @Test
    public void testNotArmedWhenAlreadyLowAtStart() {
        assertTrue(feed(handler(device(15)), 10, 9, 8, 7).isEmpty());
    }

    @Test
    public void testDisabledWithoutThreshold() {
        assertTrue(feed(handler(device(0)), 40, 5, 4, 3).isEmpty());
    }

    private static Device device(String levels) {
        Device device = device(15);
        device.set("fuelLowLevels", levels);
        return device;
    }

    @Test
    public void testParseLevels() {
        assertArrayEquals(new double[] {50, 25, 15}, FuelLowEventHandler.parseLevels("15, 50,25,25,abc,0,120", 0));
        assertArrayEquals(new double[] {15}, FuelLowEventHandler.parseLevels(null, 15));
        assertArrayEquals(new double[] {15}, FuelLowEventHandler.parseLevels(" ", 15));
        assertEquals(0, FuelLowEventHandler.parseLevels(null, 0).length);
    }

    @Test
    public void testOneAlertPerLevel() {
        List<Event> events = feed(handler(device("50,25,15")), 80, 49, 48, 40, 24, 23, 20, 14, 13, 10);
        assertEquals(3, events.size());
        assertEquals(50.0, events.get(0).getDouble("threshold"));
        assertEquals(25.0, events.get(1).getDouble("threshold"));
        assertEquals(15.0, events.get(2).getDouble("threshold"));
    }

    @Test
    public void testBigDropSendsOnlyTheLowestLevel() {
        List<Event> events = feed(handler(device("50,25,15")), 80, 10, 9, 8);
        assertEquals(1, events.size());
        assertEquals(15.0, events.get(0).getDouble("threshold"));
    }

    @Test
    public void testLevelsRearmAfterRefuel() {
        FuelLowEventHandler handler = handler(device("50,25"));
        assertEquals(2, feed(handler, 80, 49, 48, 24, 23).size());
        assertEquals(1, feed(handler, 40, 24, 23).size()); // subió a 40: solo la de 25 se rearma
        assertEquals(2, feed(handler, 90, 49, 48, 24, 23).size()); // tanque lleno: las dos otra vez
    }

}
