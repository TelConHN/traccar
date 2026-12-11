package org.traccar.handler.events;

import org.junit.jupiter.api.Test;
import org.traccar.BaseTest;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.session.cache.CacheManager;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class BatteryLowEventHandlerTest extends BaseTest {

    private long time;

    private static BatteryLowEventHandler handler(String key, Double threshold) {
        Device device = new Device();
        device.setId(1);
        if (key != null) {
            device.set(key, threshold);
        }
        Server server = new Server();
        // El límite general de lowVoltage no activa estos avisos.
        server.set("lowVoltageThreshold", 11.5);
        CacheManager cacheManager = mock(CacheManager.class);
        when(cacheManager.getObject(Device.class, 1L)).thenReturn(device);
        when(cacheManager.getServer()).thenReturn(server);
        return new BatteryLowEventHandler(cacheManager);
    }

    private List<Event> feed(
            BatteryLowEventHandler handler, String attribute, long seconds, double... values) {
        List<Event> events = new ArrayList<>();
        for (double value : values) {
            time += seconds * 1000;
            Position position = new Position();
            position.setDeviceId(1);
            position.setTime(new Date(time));
            position.set(attribute, value);
            handler.analyzePosition(position, events::add);
        }
        return events;
    }

    @Test
    public void testVehicleAlertsOnce() {
        // Suzuki Gixxer, 10 dic 2026: 12 V parqueada, intento de arranque y todo el día a 10 V.
        var events = feed(handler("vehicleBatteryThreshold", 11.5), "power", 60, 12.01, 9.04, 10.09, 10.0, 9.9, 8.41);
        assertEquals(1, events.size());
        assertEquals(BatteryLowEventHandler.ALARM_VEHICLE, events.get(0).getString(Position.KEY_ALARM));
        assertEquals(10.09, events.get(0).getDouble(Position.KEY_POWER));
        assertEquals(11.5, events.get(0).getDouble("threshold"));
    }

    @Test
    public void testEngineStartIsIgnored() {
        assertTrue(feed(handler("vehicleBatteryThreshold", 11.5), "power", 6, 12.3, 8.8, 9.5, 10.2, 14.2, 14.2).isEmpty());
    }

    @Test
    public void testAlertsAgainOnlyAfterRecovery() {
        var handler = handler("vehicleBatteryThreshold", 11.5);
        assertEquals(1, feed(handler, "power", 60, 12.5, 11, 11, 11).size());
        assertTrue(feed(handler, "power", 60, 12.5, 12.5, 11, 11, 11).isEmpty());
        assertTrue(feed(handler, "power", 300, 12.5, 12.5, 12.5, 12.5).isEmpty());
        assertEquals(1, feed(handler, "power", 60, 11, 11, 11).size());
    }

    @Test
    public void testDisabledDisconnectedOrAlreadyLow() {
        assertTrue(feed(handler(null, null), "power", 60, 12.5, 9, 9, 9).isEmpty());
        assertTrue(feed(handler("vehicleBatteryThreshold", 11.5), "power", 60, 12.5, 0, 0, 0).isEmpty());
        assertTrue(feed(handler("vehicleBatteryThreshold", 11.5), "power", 60, 9, 9, 9).isEmpty());
    }

    @Test
    public void testGpsBattery() {
        var events = feed(handler("gpsBatteryThreshold", 3.6), "battery", 60, 4.1, 3.55, 3.54);
        assertEquals(BatteryLowEventHandler.ALARM_GPS, events.get(0).getString(Position.KEY_ALARM));
        assertEquals(3.54, events.get(0).getDouble(Position.KEY_BATTERY));
        events = feed(handler("gpsBatteryLevelThreshold", 20.0), "batteryLevel", 60, 80, 19, 18);
        assertEquals(BatteryLowEventHandler.ALARM_GPS, events.get(0).getString(Position.KEY_ALARM));
        assertEquals(18, events.get(0).getDouble(Position.KEY_BATTERY_LEVEL));
    }

}
