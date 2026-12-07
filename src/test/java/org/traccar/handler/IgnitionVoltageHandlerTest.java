package org.traccar.handler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class IgnitionVoltageHandlerTest {

    private Device device;
    private CacheManager cacheManager;
    private IgnitionVoltageHandler handler;

    @BeforeEach
    public void setUp() {
        device = new Device();
        device.setId(1);
        cacheManager = mock(CacheManager.class);
        when(cacheManager.getObject(Device.class, 1L)).thenReturn(device);
        handler = new IgnitionVoltageHandler(cacheManager);
    }

    // Cada reporte procesado pasa a ser el «último» del equipo, como en Traccar.
    private Position frame(Double power, boolean accInput) {
        Position position = new Position("startek");
        position.setDeviceId(1);
        position.set(Position.KEY_IGNITION, accInput);
        if (power != null) {
            position.set(Position.KEY_POWER, power);
        }
        handler.handlePosition(position, filtered -> { });
        when(cacheManager.getPosition(1L)).thenReturn(position);
        return position;
    }

    @Test
    public void testDisabledKeepsAccInput() {
        assertTrue(frame(12.4, true).getBoolean(Position.KEY_IGNITION));
        assertFalse(frame(14.1, false).getBoolean(Position.KEY_IGNITION));
    }

    @Test
    public void testDefaultThreshold() {
        device.set("ignitionByVoltage", true);
        assertFalse(frame(12.6, true).getBoolean(Position.KEY_IGNITION)); // batería sola: apagado aunque ACC diga 1
        assertTrue(frame(13.9, false).getBoolean(Position.KEY_IGNITION)); // alternador cargando: encendido
    }

    @Test
    public void testHysteresis() {
        device.set("ignitionByVoltage", true);
        device.set("ignitionVoltage", 13.2);
        assertFalse(frame(13.0, false).getBoolean(Position.KEY_IGNITION)); // apagado y bajo el umbral
        assertTrue(frame(13.3, false).getBoolean(Position.KEY_IGNITION));
        assertTrue(frame(13.0, false).getBoolean(Position.KEY_IGNITION)); // baja un poco: sigue encendido
        assertFalse(frame(12.8, false).getBoolean(Position.KEY_IGNITION)); // 0.4 V abajo: apagado
    }

    @Test
    public void testMissingPowerKeepsLast() {
        device.set("ignitionByVoltage", true);
        frame(14.0, false);
        assertTrue(frame(null, false).getBoolean(Position.KEY_IGNITION));
    }

    @Test
    public void testMissingPowerWithoutHistoryRemovesAcc() {
        device.set("ignitionByVoltage", true);
        assertFalse(frame(null, true).hasAttribute(Position.KEY_IGNITION));
    }

    @Test
    public void testThresholdFromDeviceAttribute() {
        device.set("ignitionByVoltage", true);
        device.set("ignitionVoltage", 27.0); // sistema de 24 V
        assertEquals(false, frame(26.0, false).getBoolean(Position.KEY_IGNITION));
        assertEquals(true, frame(27.6, false).getBoolean(Position.KEY_IGNITION));
    }

}
