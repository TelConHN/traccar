package org.traccar.reports;

import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.traccar.handler.FuelSensorHandler;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.reports.model.FuelReportItem;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FuelReportProviderTest {

    private static final ZoneId UTC = ZoneId.of("UTC");

    private static Date at(String time) {
        return Date.from(Instant.parse(time));
    }

    private static Position position(String time, double fuel, double level) {
        Position position = new Position();
        position.setFixTime(at(time));
        position.set(Position.KEY_FUEL, fuel);
        position.set(Position.KEY_FUEL_LEVEL, level);
        return position;
    }

    private static Event event(String type, String time, Double before, Double after) {
        Event event = new Event();
        event.setType(type);
        event.setEventTime(at(time));
        if (before != null) {
            event.set("before", before);
            event.set("after", after);
        }
        return event;
    }

    // Reportes de ejemplo: el primero y el último de cada día que tenga datos.
    private static FuelReportProvider.Positions edges(List<Position> list) {
        return (from, to, end) -> {
            Position found = null;
            for (Position position : list) {
                Date time = position.getFixTime();
                if (!time.before(from) && time.before(to) && (found == null || end)) {
                    found = position;
                }
            }
            return found;
        };
    }

    private static Device device() {
        Device device = new Device();
        device.setId(1);
        device.setName("Generador principal");
        return device;
    }

    @Test
    public void testDayWithLoadDropAndIgnition() throws Exception {
        List<Position> positions = List.of(
                position("2026-12-01T00:05:00Z", 200, 50),
                position("2026-12-01T23:50:00Z", 248, 62));
        List<Event> events = List.of(
                event(Event.TYPE_IGNITION_ON, "2026-12-01T06:00:00Z", null, null),
                event(Event.TYPE_DEVICE_FUEL_INCREASE, "2026-12-01T07:45:00Z", 180.0, 300.0),
                event(Event.TYPE_IGNITION_OFF, "2026-12-01T12:30:00Z", null, null),
                event(Event.TYPE_DEVICE_FUEL_DROP, "2026-12-01T22:10:00Z", 270.0, 252.0));
        List<FuelReportItem> items = FuelReportProvider.calculate(device(),
                at("2026-12-01T00:00:00Z"), at("2026-12-02T00:00:00Z"), UTC, events, false, edges(positions));

        assertEquals(1, items.size());
        FuelReportItem day = items.get(0);
        assertEquals(200, day.getStartFuel());
        assertEquals(248, day.getEndFuel());
        assertEquals(120, day.getLoaded());
        assertEquals(18, day.getLost());
        assertEquals(54, day.getSpent()); // 200 + 120 - 18 - 248
        assertEquals(400, day.getCapacity());
        assertTrue(day.getIgnitionKnown());
        assertEquals(1, day.getSegments().size());
        assertEquals(6.5 * 3600_000, day.getEngineTime());
    }

    @Test
    public void testRiseWithoutLoadEventIsNotALoad() throws Exception {
        // Sin contadores (unidades que no calibra el admin): una subida sin evento no se sabe qué fue.
        List<Position> positions = List.of(
                position("2026-12-01T01:00:00Z", 100, 25),
                position("2026-12-01T20:00:00Z", 130, 32.5));
        FuelReportItem day = FuelReportProvider.calculate(device(), at("2026-12-01T00:00:00Z"),
                at("2026-12-02T00:00:00Z"), UTC, List.of(), null, edges(positions)).get(0);
        assertEquals(0, day.getSpent());
        assertEquals(0, day.getLoaded());
        assertFalse(day.getIgnitionKnown()); // sin eventos ni reportes con ignición
    }

    @Test
    public void testCountersFromFuelSensor() throws Exception {
        // Calibradas en el admin: lo que cargó, gastó y perdió sale de los contadores, aunque no haya avisos.
        Position first = position("2026-12-01T00:05:00Z", 500.1, 81);
        first.set(FuelSensorHandler.KEY_LOADED, 1000.0);
        first.set(FuelSensorHandler.KEY_SPENT, 300.0);
        first.set(FuelSensorHandler.KEY_LOST, 25.66);
        Position last = position("2026-12-01T23:50:00Z", 474.44, 77);
        last.set(FuelSensorHandler.KEY_LOADED, 1012.83);
        last.set(FuelSensorHandler.KEY_SPENT, 338.49);
        last.set(FuelSensorHandler.KEY_LOST, 25.66);
        FuelReportItem day = FuelReportProvider.calculate(device(), at("2026-12-01T00:00:00Z"),
                at("2026-12-02T00:00:00Z"), UTC, List.of(), null, edges(List.of(first, last))).get(0);
        assertEquals(12.8, day.getLoaded());
        assertEquals(38.5, day.getSpent());
        assertEquals(0, day.getLost());
        assertEquals(day.getEndFuel(), day.getStartFuel() + 12.83 - 38.49, 0.01); // inicio + cargó - gastó = final
    }

    @Test
    public void testIgnitionAcrossMidnightAndMissingDay() throws Exception {
        List<Position> positions = new ArrayList<>(List.of(
                position("2026-12-01T10:00:00Z", 300, 75),
                position("2026-12-01T23:00:00Z", 280, 70),
                // 2 de diciembre sin reportes
                position("2026-12-03T01:00:00Z", 270, 67.5),
                position("2026-12-03T09:00:00Z", 250, 62.5)));
        List<Event> events = List.of(
                event(Event.TYPE_IGNITION_ON, "2026-12-01T22:00:00Z", null, null),
                event(Event.TYPE_IGNITION_OFF, "2026-12-03T02:00:00Z", null, null),
                event(Event.TYPE_IGNITION_ON, "2026-12-03T08:00:00Z", null, null));
        List<FuelReportItem> items = FuelReportProvider.calculate(device(),
                at("2026-12-01T00:00:00Z"), at("2026-12-04T00:00:00Z"), UTC, events, false, edges(positions));

        assertEquals(2, items.size()); // el día sin reportes no sale
        assertEquals(2 * 3600_000, items.get(0).getEngineTime()); // 22:00 a medianoche
        FuelReportItem last = items.get(1);
        assertEquals(2, last.getSegments().size());
        assertEquals(2 * 3600_000 + 3600_000, last.getEngineTime()); // 00:00-02:00 y 08:00-09:00 (último reporte)
        assertTrue(last.getSegments().get(1).getOpen());
        assertFalse(last.getSegments().get(0).getOpen());
    }

    @Test
    public void testExcelInGallons() throws Exception {
        List<Position> positions = List.of(
                position("2026-12-01T00:05:00Z", 200, 50),
                position("2026-12-01T23:50:00Z", 248, 62));
        List<Event> events = List.of(
                event(Event.TYPE_DEVICE_FUEL_INCREASE, "2026-12-01T07:45:00Z", 180.0, 300.0),
                event(Event.TYPE_DEVICE_FUEL_DROP, "2026-12-01T22:10:00Z", 270.0, 252.0));
        List<FuelReportItem> items = FuelReportProvider.calculate(device(),
                at("2026-12-01T00:00:00Z"), at("2026-12-02T00:00:00Z"), UTC, events, null, edges(positions));
        List<FuelReportExcel.Unit> units = List.of(
                new FuelReportExcel.Unit(1, "Generador principal", "Encendido", 248, 400, 15));

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        FuelReportExcel.write(output, "Cliente", "1 dic 2026 al 1 dic 2026", "1 dic 2026, 12:00", UTC,
                FuelReportExcel.Measure.GALLONS, units, items);

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(output.toByteArray()))) {
            assertEquals(3, workbook.getNumberOfSheets());
            Sheet summary = workbook.getSheet("Resumen");
            assertEquals("Tiene ahora (gal)", summary.getRow(3).getCell(2).getStringCellValue());
            assertEquals(65.5, summary.getRow(4).getCell(2).getNumericCellValue()); // 248 L
            assertEquals("Sin dato", summary.getRow(4).getCell(6).getStringCellValue()); // sin ignición
            Sheet changes = workbook.getSheet("Cargas y pérdidas");
            assertEquals("Carga", changes.getRow(4).getCell(2).getStringCellValue());
            assertEquals("Pérdida", changes.getRow(5).getCell(2).getStringCellValue());
        }
    }

    @Test
    public void testPercentWithoutCapacityIsEmpty() {
        assertNull(FuelReportExcel.convert(100, 0, FuelReportExcel.Measure.PERCENT));
        assertEquals(25.0, FuelReportExcel.convert(100, 400, FuelReportExcel.Measure.PERCENT));
    }

}
