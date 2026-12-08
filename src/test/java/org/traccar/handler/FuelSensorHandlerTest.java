package org.traccar.handler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class FuelSensorHandlerTest {

    private Device device;
    private FuelSensorHandler handler;

    @BeforeEach
    public void setUp() {
        device = new Device();
        device.setId(1);
        device.set(FuelSensorHandler.ATTRIBUTE_INPUT, "adc2");
        device.set(FuelSensorHandler.ATTRIBUTE_SCALE, 50.0);
        device.set(FuelSensorHandler.ATTRIBUTE_OFFSET, 3.5);
        device.set(FuelSensorHandler.ATTRIBUTE_DEAD_ZONE, 3.0);
        device.set(FuelSensorHandler.ATTRIBUTE_MEDIAN, 3);
        // Tabla de llenado: 0 L a 3.4 cm, 12 L a 9 cm, 24 L a 13.2 cm, 48 L a 20 cm
        device.set(FuelSensorHandler.ATTRIBUTE_CURVE, "3.4:0,9:12,13.2:24,20:48");
        CacheManager cacheManager = mock(CacheManager.class);
        when(cacheManager.getObject(Device.class, 1L)).thenReturn(device);
        handler = new FuelSensorHandler(cacheManager);
    }

    private Position frame(Double voltage) {
        Position position = new Position("startek");
        position.setDeviceId(1);
        if (voltage != null) {
            position.set("adc2", voltage);
        }
        handler.handlePosition(position, filtered -> { });
        return position;
    }

    @Test
    public void testInterpolatesWithOffset() {
        Position position = frame(0.152); // 0.152 × 50 + 3.5 = 11.1 cm: a medio camino entre 9 y 13.2 cm = 18 L
        assertEquals(18, position.getDouble(Position.KEY_FUEL), 0.01);
        assertEquals(38, position.getDouble(Position.KEY_FUEL_LEVEL), 0.01);
    }

    @Test
    public void testIgnoresSpike() {
        frame(0.152);
        frame(0.152);
        Position spike = frame(0.9);
        assertEquals(18, spike.getDouble(Position.KEY_FUEL), 0.01);
        assertEquals(18, frame(0.152).getDouble(Position.KEY_FUEL), 0.01);
    }

    @Test
    public void testDoesNotFlickerBetweenTwoSteps() {
        // Nivel justo entre dos pasos de 0.01 V: la lectura alterna y el valor no se mueve.
        double first = frame(0.15).getDouble(Position.KEY_FUEL);
        for (int i = 0; i < 5; i++) {
            assertEquals(first, frame(0.16).getDouble(Position.KEY_FUEL), 0.001);
            assertEquals(first, frame(0.15).getDouble(Position.KEY_FUEL), 0.001);
        }
    }

    @Test
    public void testChangesAfterEnoughDifferentReadings() {
        frame(0.152);
        frame(0.2);
        assertEquals(18, frame(0.2).getDouble(Position.KEY_FUEL), 0.01); // 2 de 3: todavía no
        Position changed = frame(0.21); // 3 seguidas distintas: pasa a la mediana (0.2 V = 13.5 cm)
        assertEquals(24 + 24 * (13.5 - 13.2) / 6.8, changed.getDouble(Position.KEY_FUEL), 0.01);
    }

    @Test
    public void testAboveLastPointKeepsCapacity() {
        Position position = frame(0.8);
        assertEquals(48, position.getDouble(Position.KEY_FUEL), 0.01);
    }

    @Test
    public void testBelowFirstPointOrDeadZoneWritesNothing() {
        device.set(FuelSensorHandler.ATTRIBUTE_OFFSET, 0.0);
        device.set(FuelSensorHandler.ATTRIBUTE_MEDIAN, 1);
        assertFalse(frame(0.065).hasAttribute(Position.KEY_FUEL)); // 3.25 cm: antes del primer punto (3.4 cm)
        assertFalse(frame(0.05).hasAttribute(Position.KEY_FUEL)); // 2.5 cm: zona muerta
    }

    @Test
    public void testWithoutCalibrationOrInputDoesNothing() {
        assertFalse(frame(null).hasAttribute(Position.KEY_FUEL));
        device.getAttributes().remove(FuelSensorHandler.ATTRIBUTE_CURVE);
        assertFalse(frame(0.2).hasAttribute(Position.KEY_FUEL));
    }

    @Test
    public void testInvalidCurveDoesNothing() {
        device.set(FuelSensorHandler.ATTRIBUTE_CURVE, "10:5,8:6");
        assertFalse(frame(0.2).hasAttribute(Position.KEY_FUEL));
    }

}
