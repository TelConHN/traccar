package org.traccar.handler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Request;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class FuelSensorHandlerTest {

    private static final long START = 1_765_000_000_000L;

    private Device device;
    private CacheManager cacheManager;
    private Storage storage;
    private List<Position> stored;
    private FuelSensorHandler handler;
    private long minute;

    @BeforeEach
    public void setUp() throws Exception {
        device = new Device();
        device.setId(1);
        device.set(FuelSensorHandler.ATTRIBUTE_INPUT, "adc2");
        device.set(FuelSensorHandler.ATTRIBUTE_SCALE, 50.0);
        device.set(FuelSensorHandler.ATTRIBUTE_OFFSET, 3.5);
        device.set(FuelSensorHandler.ATTRIBUTE_DEAD_ZONE, 3.0);
        // Tabla de llenado: 0 L a 3.4 cm, 12 L a 9 cm, 24 L a 13.2 cm, 48 L a 20 cm
        device.set(FuelSensorHandler.ATTRIBUTE_CURVE, "3.4:0,9:12,13.2:24,20:48");
        cacheManager = mock(CacheManager.class);
        when(cacheManager.getObject(Device.class, 1L)).thenReturn(device);
        stored = new ArrayList<>();
        storage = mock(Storage.class);
        when(storage.getObjectsStream(eq(Position.class), any(Request.class)))
                .thenAnswer(invocation -> new ArrayList<>(stored).stream());
        handler = new FuelSensorHandler(cacheManager, storage);
        minute = 0;
    }

    /** Lo que ya está en la base, sin pasar por el handler (posiciones de antes). */
    private void store(double voltage) {
        Position position = new Position("startek");
        position.setDeviceId(1);
        position.setFixTime(new Date(START + minute++ * 60_000));
        position.set("adc2", voltage);
        stored.add(position);
    }

    private Position frame(Double voltage) {
        Position position = new Position("startek");
        position.setDeviceId(1);
        position.setFixTime(new Date(START + minute++ * 60_000));
        if (voltage != null) {
            position.set("adc2", voltage);
        }
        handler.handlePosition(position, filtered -> { });
        stored.add(position);
        return position;
    }

    @Test
    public void testInterpolatesWithOffset() {
        Position position = frame(0.15); // 0.15 × 50 + 3.5 = 11 cm: entre 9 cm (12 L) y 13.2 cm (24 L)
        assertEquals(12 + 12 * 2 / 4.2, position.getDouble(Position.KEY_FUEL), 0.01);
        assertEquals(37, position.getDouble(Position.KEY_FUEL_LEVEL), 0.01);
    }

    @Test
    public void testShowsOnlyMarkedValuesAndDoesNotFlicker() {
        // Nivel justo entre dos pasos de 0.01 V: la lectura alterna; lo mostrado es una de las dos y no se mueve.
        for (int i = 0; i < 12; i++) {
            frame(i % 2 == 0 ? 0.16 : 0.15);
        }
        double first = frame(0.15).getDouble(Position.KEY_FUEL);
        double low = 12 + 12 * 2 / 4.2;
        double high = 12 + 12 * 2.5 / 4.2;
        assertTrue(Math.abs(first - low) < 0.01 || Math.abs(first - high) < 0.01);
        for (int i = 0; i < 600; i++) {
            Position position = frame(i % 2 == 0 ? 0.16 : 0.15);
            assertEquals(first, position.getDouble(Position.KEY_FUEL), 0.001);
        }
        Position last = frame(0.16);
        assertEquals(0, last.getDouble(FuelSensorHandler.KEY_LOADED), 0.001);
        assertEquals(0, last.getDouble(FuelSensorHandler.KEY_LOST), 0.001);
    }

    @Test
    public void testCountsARealLoad() {
        for (int i = 0; i < 60; i++) {
            frame(0.15);
        }
        Position during = null;
        for (int i = 0; i < 60; i++) {
            Position position = frame(0.25); // 16 cm: 24 + 24 × 2.8 / 6.8 L
            if (during == null && position.hasAttribute(FuelSensorHandler.KEY_CHANGE)) {
                during = position;
            }
        }
        double before = 12 + 12 * 2 / 4.2;
        double after = 24 + 24 * 2.8 / 6.8;
        assertTrue(during != null, "avisa mientras el cambio sigue");
        assertEquals(after - before, during.getDouble(FuelSensorHandler.KEY_CHANGE), 0.01);
        Position last = frame(0.25);
        assertEquals(after, last.getDouble(Position.KEY_FUEL), 0.01);
        assertEquals(after - before, last.getDouble(FuelSensorHandler.KEY_LOADED), 0.01);
    }

    @Test
    public void testKeepsGoingAfterRestart() {
        Position last = null;
        for (int i = 0; i < 30; i++) {
            last = frame(0.15);
        }
        when(cacheManager.getPosition(1L)).thenReturn(last);
        handler = new FuelSensorHandler(cacheManager, storage); // Traccar reinicia (todavía ajustándose)
        Position next = frame(0.16);
        assertEquals(last.getDouble(Position.KEY_FUEL), next.getDouble(Position.KEY_FUEL), 0.001);
        assertEquals(last.getDouble(FuelSensorHandler.KEY_LOADED), next.getDouble(FuelSensorHandler.KEY_LOADED));
    }

    @Test
    public void testKeepsGoingAfterRestartOnceAdjusted() {
        Position last = null;
        for (int i = 0; i < 25 * 60; i++) {
            last = frame(0.15);
        }
        assertFalse(last.getBoolean(FuelSensorHandler.KEY_CALIBRATING));
        when(cacheManager.getPosition(1L)).thenReturn(last);
        stored.clear(); // con el estado guardado no hace falta leer la base
        handler = new FuelSensorHandler(cacheManager, storage);
        assertEquals(last.getDouble(Position.KEY_FUEL), frame(0.15).getDouble(Position.KEY_FUEL), 0.001);
    }

    @Test
    public void testStartsWithTheMostMarkedValueOfTheLastDay() {
        // Las últimas 24 h el sensor marcó casi siempre 0.15; justo al arrancar, 10 min seguidos de 0.16.
        for (int i = 0; i < 600; i++) {
            store(i % 5 == 0 ? 0.16 : 0.15);
        }
        double low = 12 + 12 * 2 / 4.2;
        Position position = null;
        for (int i = 0; i < 10; i++) {
            position = frame(0.16);
            assertEquals(low, position.getDouble(Position.KEY_FUEL), 0.01);
        }
        assertEquals(0, position.getDouble(FuelSensorHandler.KEY_LOADED), 0.001);
    }

    @Test
    public void testReadsHistoryAgainWhenRestartedWhileAdjusting() {
        // Estado guardado de cuando arrancó en 0.16 sin leer la base (versión anterior): se rearma con la base.
        for (int i = 0; i < 600; i++) {
            store(0.15);
        }
        Position old = new Position("startek");
        old.setDeviceId(1);
        old.setFixTime(new Date(START + minute * 60_000 - 1));
        old.set(FuelSensorHandler.KEY_LEVEL, 0.16);
        old.set(FuelSensorHandler.KEY_SHOWN, 0.16);
        old.set(FuelSensorHandler.KEY_LOADED, 5.0);
        old.set(FuelSensorHandler.KEY_SPENT, 0.0);
        old.set(FuelSensorHandler.KEY_LOST, 0.0);
        when(cacheManager.getPosition(1L)).thenReturn(old);
        Position next = frame(0.15);
        assertEquals(12 + 12 * 2 / 4.2, next.getDouble(Position.KEY_FUEL), 0.01);
        assertEquals(5.0, next.getDouble(FuelSensorHandler.KEY_LOADED), 0.001);
    }

    @Test
    public void testRateFromTelconIsCorrectedAndSurvivesARestart() {
        Position position = null;
        for (int i = 0; i < 30; i++) {
            position = frame(0.30);
        }
        assertFalse(position.hasAttribute(FuelSensorHandler.KEY_RATE)); // Telcon no ha puesto nada
        device.set(FuelSensorHandler.ATTRIBUTE_PER_HOUR, 6.0);
        position = frame(0.30);
        assertEquals(6.0, position.getDouble(FuelSensorHandler.KEY_RATE));
        // dos horas de trabajo, de 0.30 a 0.24 V, y tres apagado
        for (int i = 0; i < 300; i++) {
            Position next = new Position("startek");
            next.setDeviceId(1);
            next.setFixTime(new Date(START + minute++ * 60_000));
            next.set("adc2", Math.round((0.30 - 0.06 * Math.min(i, 120) / 120) * 100) / 100.0);
            next.set(Position.KEY_IGNITION, i < 120);
            if (i == 200) {
                when(cacheManager.getPosition(1L)).thenReturn(position);
                handler = new FuelSensorHandler(cacheManager, storage);
            }
            handler.handlePosition(next, filtered -> { });
            stored.add(next);
            position = next;
        }
        double spent = position.getDouble(FuelSensorHandler.KEY_SPENT);
        assertTrue(spent > 0);
        assertEquals((6.0 * 2 + spent) / 4, position.getDouble(FuelSensorHandler.KEY_RATE), 0.2);
    }

    @Test
    public void testAboveLastPointKeepsCapacity() {
        Position position = frame(0.8);
        assertEquals(48, position.getDouble(Position.KEY_FUEL), 0.01);
    }

    @Test
    public void testBelowFirstPointOrDeadZoneWritesNothing() throws Exception {
        device.set(FuelSensorHandler.ATTRIBUTE_OFFSET, 0.0);
        assertFalse(frame(0.065).hasAttribute(Position.KEY_FUEL)); // 3.25 cm: antes del primer punto (3.4 cm)
        setUp();
        device.set(FuelSensorHandler.ATTRIBUTE_OFFSET, 0.0);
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
