package org.traccar.reports;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FuelReportProviderTest {

    private static final ZoneId UTC = ZoneId.of("UTC");

    // El periodo de las pruebas termina después: «ahora» cae en su último día.
    private static final Date NOW = at("2026-12-01T00:00:01Z");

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
                at("2026-12-01T00:00:00Z"), at("2026-12-02T00:00:00Z"), UTC, events, false, edges(positions), NOW);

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
                at("2026-12-02T00:00:00Z"), UTC, List.of(), null, edges(positions), NOW).get(0);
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
                at("2026-12-02T00:00:00Z"), UTC, List.of(), null, edges(List.of(first, last)), NOW).get(0);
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
                at("2026-12-01T00:00:00Z"), at("2026-12-04T00:00:00Z"), UTC, events, false, edges(positions), NOW);

        assertEquals(2, items.size()); // el día sin reportes no sale
        assertEquals(2 * 3600_000, items.get(0).getEngineTime()); // 22:00 a medianoche
        FuelReportItem last = items.get(1);
        assertEquals(2, last.getSegments().size());
        assertEquals(2 * 3600_000 + 3600_000, last.getEngineTime()); // 00:00-02:00 y 08:00-09:00 (último reporte)
        assertTrue(last.getSegments().get(1).getOpen());
        assertFalse(last.getSegments().get(0).getOpen());
    }

    private static Device calibrated() {
        Device device = device();
        device.set(FuelSensorHandler.ATTRIBUTE_CURVE, "0:0,20.5:526.02");
        device.set(FuelSensorHandler.ATTRIBUTE_SCALE, 50.0);
        return device;
    }

    private static Position counted(String time, double fuel, double loaded, double spent) {
        Position position = position(time, fuel, Math.round(fuel / 5.2602));
        position.set(FuelSensorHandler.KEY_LOADED, loaded);
        position.set(FuelSensorHandler.KEY_SPENT, spent);
        position.set(FuelSensorHandler.KEY_LOST, 0.0);
        return position;
    }

    // El generador del 25 al 29 de diciembre de 2026: el 29 la lectura se corrigió 12.83 L al reiniciar.
    private static List<FuelReportItem> generator(Date now) throws Exception {
        List<Position> positions = List.of(
                counted("2026-12-25T00:00:10Z", 500.1, 0, 0),
                counted("2026-12-25T23:59:00Z", 461.61, 0, 38.49),
                counted("2026-12-27T00:01:00Z", 461.61, 0, 38.49),
                counted("2026-12-27T23:59:00Z", 461.61, 0, 38.49),
                counted("2026-12-29T00:01:00Z", 461.61, 0, 38.49),
                counted("2026-12-29T21:00:00Z", 448.78, 0, 38.49));
        List<Event> events = List.of(
                event(Event.TYPE_IGNITION_ON, "2026-12-27T08:52:00Z", null, null),
                event(Event.TYPE_IGNITION_OFF, "2026-12-27T09:02:00Z", null, null),
                event(Event.TYPE_IGNITION_ON, "2026-12-27T17:50:00Z", null, null),
                event(Event.TYPE_IGNITION_OFF, "2026-12-27T17:58:00Z", null, null));
        return FuelReportProvider.calculate(calibrated(), at("2026-12-25T00:00:00Z"),
                at("2026-12-30T00:00:00Z"), UTC, events, false, edges(positions), now);
    }

    @Test
    public void testCorrectedReadingIsShownApart() throws Exception {
        List<FuelReportItem> items = generator(at("2026-12-29T21:00:00Z"));
        assertEquals(3, items.size());
        assertEquals(38.5, items.get(0).getSpent());
        assertEquals(0, items.get(0).getAdjusted());
        FuelReportItem last = items.get(2);
        assertEquals(0, last.getSpent());
        assertEquals(0, last.getLost());
        assertEquals(-12.8, last.getAdjusted());
        assertEquals(526.02, last.getCapacity());
        assertEquals(12.8, last.getStep());
    }

    @Test
    public void testLateStepGoesToTheDayItWasSpent() throws Exception {
        List<FuelReportItem> items = generator(at("2026-12-29T21:00:00Z"));
        FuelReportProvider.settle(items);
        assertEquals(51.3, items.get(0).getSpent());
        assertTrue(items.get(0).getRefined());
        assertEquals(448.78, items.get(0).getEndFuel(), 0.05);
        assertEquals(448.78, items.get(1).getStartFuel(), 0.05);
        assertEquals(448.78, items.get(1).getEndFuel(), 0.05);
        assertEquals(448.78, items.get(2).getStartFuel(), 0.05);
        assertEquals(448.78, items.get(2).getEndFuel(), 0.05);
        assertEquals(0, items.get(2).getAdjusted());
    }

    private static FuelReportItem oneDay(String from, String to) throws Exception {
        List<Position> positions = List.of(
                counted("2026-12-25T00:00:10Z", 500.1, 0, 0), counted("2026-12-25T23:59:00Z", 461.61, 0, 38.49),
                counted("2026-12-27T00:01:00Z", 461.61, 0, 38.49), counted("2026-12-27T23:59:00Z", 461.61, 0, 38.49),
                counted("2026-12-29T00:01:00Z", 461.61, 0, 38.49), counted("2026-12-29T21:00:00Z", 448.78, 0, 38.49));
        List<FuelReportItem> items = FuelReportProvider.settled(calibrated(), at(from), at(to), UTC,
                at("2026-12-29T21:00:00Z"), new FuelReportProvider.Events() {
                    @Override
                    public List<Event> between(Date start, Date end) {
                        return List.of();
                    }

                    @Override
                    public Event ignitionBefore(Date time) {
                        return null;
                    }
                }, edges(positions));
        assertEquals(1, items.size());
        return items.get(0);
    }

    @Test
    public void testOneDayAloneGivesTheSame() throws Exception {
        FuelReportItem use = oneDay("2026-12-25T00:00:00Z", "2026-12-26T00:00:00Z");
        assertEquals(51.3, use.getSpent());
        assertEquals(448.78, use.getEndFuel(), 0.05);
        FuelReportItem after = oneDay("2026-12-27T00:00:00Z", "2026-12-28T00:00:00Z");
        assertEquals(0, after.getSpent());
        assertEquals(448.78, after.getStartFuel(), 0.05);
        FuelReportItem last = oneDay("2026-12-29T00:00:00Z", "2026-12-30T00:00:00Z");
        assertEquals(448.78, last.getStartFuel(), 0.05);
        assertEquals(0, last.getAdjusted());
    }

    @Test
    public void testStepOfShortRunsGoesToTheRunTheFilterSays() throws Exception {
        List<FuelReportItem> items = generator(at("2026-12-29T21:00:00Z"));
        items.get(2).setSettledRun(at("2026-12-27T17:58:00Z")); // no al 25, que gastó más
        FuelReportProvider.settle(items);
        assertEquals(38.5, items.get(0).getSpent());
        assertEquals(12.8, items.get(1).getSpent());
        assertEquals(461.61, items.get(1).getStartFuel(), 0.05);
        assertEquals(448.78, items.get(1).getEndFuel(), 0.05);
        assertEquals(0, items.get(2).getAdjusted());
    }

    @Test
    public void testAdjustmentWithoutRecentUseStaysApart() throws Exception {
        List<FuelReportItem> items = generator(at("2026-12-29T21:00:00Z"));
        items.remove(0); // sin el día del consumo
        FuelReportProvider.settle(items);
        assertEquals(-12.8, items.get(1).getAdjusted());
        items.get(1).setAdjusted(-40); // más de un escalón: recalibración
        items.get(0).setSpent(10);
        FuelReportProvider.settle(items);
        assertEquals(-40, items.get(1).getAdjusted());
    }

    @Test
    public void testUseBetweenDaysIsNotLost() throws Exception {
        // Sin reportes entre el cierre de un día y el comienzo del siguiente, y en medio gastó 20 L.
        List<Position> positions = List.of(
                counted("2026-12-01T01:00:00Z", 300, 0, 0),
                counted("2026-12-01T20:00:00Z", 300, 0, 0),
                counted("2026-12-02T06:00:00Z", 280, 0, 20),
                counted("2026-12-02T20:00:00Z", 280, 0, 20));
        List<FuelReportItem> both = FuelReportProvider.calculate(calibrated(), at("2026-12-01T00:00:00Z"),
                at("2026-12-03T00:00:00Z"), UTC, List.of(), false, edges(positions), NOW);
        assertEquals(300, both.get(1).getStartFuel());
        assertEquals(20, both.get(1).getSpent());
        assertEquals(0, both.get(1).getAdjusted());
        // Pedir solo ese día da lo mismo que pedir los dos.
        FuelReportItem alone = FuelReportProvider.calculate(calibrated(), at("2026-12-02T00:00:00Z"),
                at("2026-12-03T00:00:00Z"), UTC, List.of(), false, edges(positions), NOW).get(0);
        assertEquals(20, alone.getSpent());
        assertEquals(300, alone.getStartFuel());
    }

    @Test
    public void testCountersBackToZeroStartOver() throws Exception {
        List<Position> positions = List.of(
                counted("2026-12-01T01:00:00Z", 300, 50, 80),
                counted("2026-12-01T20:00:00Z", 300, 50, 80),
                counted("2026-12-02T06:00:00Z", 320, 0, 0),
                counted("2026-12-02T20:00:00Z", 310, 0, 10));
        FuelReportItem second = FuelReportProvider.calculate(calibrated(), at("2026-12-01T00:00:00Z"),
                at("2026-12-03T00:00:00Z"), UTC, List.of(), false, edges(positions), NOW).get(1);
        assertEquals(320, second.getStartFuel());
        assertEquals(10, second.getSpent());
        assertEquals(0, second.getAdjusted());
    }

    @Test
    public void testPastPeriodDoesNotSayNow() throws Exception {
        List<Position> positions = List.of(
                position("2026-12-01T10:00:00Z", 300, 75), position("2026-12-01T23:00:00Z", 280, 70));
        List<Event> events = List.of(event(Event.TYPE_IGNITION_ON, "2026-12-01T22:00:00Z", null, null));
        FuelReportItem day = FuelReportProvider.calculate(device(), at("2026-12-01T00:00:00Z"),
                at("2026-12-02T00:00:00Z"), UTC, events, false, edges(positions), at("2026-12-05T00:00:00Z")).get(0);
        assertFalse(day.getSegments().get(0).getOpen());
        assertEquals(2 * 3600_000, day.getEngineTime()); // hasta medianoche
    }

    @Test
    public void testLowUsesTheLowestLevel() {
        Device device = device();
        device.set("fuelLowThreshold", 80);
        assertEquals(80, FuelReportProvider.lowThreshold(device));
        device.set("fuelLowLevels", "80,50,15");
        assertEquals(15, FuelReportProvider.lowThreshold(device));
        assertEquals(0, FuelReportProvider.lowThreshold(device()));
    }

    private static XSSFWorkbook excel(FuelReportExcel.Measure measure, List<FuelReportExcel.Unit> units,
            List<FuelReportItem> items, String from, String to, String now) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        FuelReportExcel.write(output, "Cliente", at(from), at(to), at(now), UTC, measure, units, items);
        String copy = System.getProperty("fuel.excel.dir");
        if (copy != null) {
            Files.write(Path.of(copy, measure + ".xlsx"), output.toByteArray());
        }
        return new XSSFWorkbook(new ByteArrayInputStream(output.toByteArray()));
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
                at("2026-12-01T00:00:00Z"), at("2026-12-02T00:00:00Z"), UTC, events, null, edges(positions), NOW);
        List<FuelReportExcel.Unit> units = List.of(
                new FuelReportExcel.Unit(1, "Generador principal", "Encendido", 400, 15, false, true, false));

        try (XSSFWorkbook workbook = excel(FuelReportExcel.Measure.GALLONS, units, items,
                "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z", "2026-12-05T12:00:00Z")) {
            assertEquals(3, workbook.getNumberOfSheets());
            Sheet summary = workbook.getSheet("Resumen");
            assertEquals("Cerró (gal)", summary.getRow(10).getCell(6).getStringCellValue()); // periodo pasado
            assertEquals(65.5, summary.getRow(11).getCell(6).getNumericCellValue()); // 248 L
            assertEquals("Sin dato", summary.getRow(11).getCell(2).getStringCellValue()); // sin ignición
            assertEquals(1, workbook.getAllPictures().size());
            Sheet changes = workbook.getSheet("Cargas y pérdidas");
            assertEquals("Carga", changes.getRow(3).getCell(2).getStringCellValue());
            assertEquals("Pérdida", changes.getRow(4).getCell(2).getStringCellValue());
        }
    }

    @Test
    public void testExcelShowsWhatEachDayUsedAndKeepsEmptyDays() throws Exception {
        List<FuelReportItem> items = new ArrayList<>(generator(at("2026-12-29T21:00:00Z")));
        items.forEach(item -> item.setRate(30));
        FuelReportProvider.settle(items);
        FuelReportProvider.estimate(items);
        FuelReportItem demo = new FuelReportItem();
        demo.setDeviceId(2);
        demo.setDay(at("2026-12-25T00:00:00Z"));
        demo.setStartFuel(79);
        demo.setSpent(61);
        demo.setUsed(61);
        demo.setEndFuel(18);
        items.add(demo);
        List<FuelReportExcel.Unit> units = List.of(
                new FuelReportExcel.Unit(1, "BaiFa BF-C300DS-60", "Apagado", 526.02, 15, true, true, false),
                new FuelReportExcel.Unit(2, "Furgón frío (demo)", "Encendido", 0, 0, false, false, true));
        for (FuelReportExcel.Measure measure : FuelReportExcel.Measure.values()) {
            try (XSSFWorkbook workbook = excel(measure, units, items,
                    "2026-12-25T00:00:00Z", "2026-12-30T00:00:00Z", "2026-12-29T21:00:00Z")) {
                Sheet summary = workbook.getSheet("Resumen");
                Row unit = summary.getRow(11);
                assertEquals("3 de 5", unit.getCell(7).getStringCellValue());
                assertEquals("Sin medición", summary.getRow(12).getCell(4).getStringCellValue());
                Row total = summary.getRow(13);
                assertEquals("Total (sin demostración)", total.getCell(0).getStringCellValue());
                assertEquals(unit.getCell(3).getNumericCellValue(), total.getCell(3).getNumericCellValue());
                assertTrue(total.getCell(3).getCellStyle().getDataFormatString().contains("≈"));
                Sheet daily = workbook.getSheet("Día por día");
                assertEquals(2 + 2 * 5, daily.getLastRowNum()); // todos los días de las dos unidades
                assertEquals("Sin datos ese día", daily.getRow(4).getCell(9).getStringCellValue());
                double sum = 0;
                for (int i = 3; i < 8; i++) {
                    sum += daily.getRow(i).getCell(3).getCellType() == CellType.NUMERIC
                            ? daily.getRow(i).getCell(3).getNumericCellValue() : 0;
                }
                assertEquals(unit.getCell(3).getNumericCellValue(), sum, 0.11);
                Row short27 = daily.getRow(5);
                assertEquals(2, short27.getCell(8).getNumericCellValue());
                assertTrue(short27.getCell(3).getNumericCellValue() > 0);
                assertTrue(short27.getCell(3).getCellStyle().getDataFormatString().contains("≈"));
            }
        }
    }

    private static FuelReportItem use(double hours, double spent) {
        FuelReportItem item = new FuelReportItem();
        item.setEngineTime(Math.round(hours * 3_600_000));
        item.setSpent(spent);
        item.setStep(12.8);
        item.setRate(30);
        return item;
    }

    private static List<Double> used(FuelReportItem... items) {
        FuelReportProvider.estimate(List.of(items));
        return Arrays.stream(items).map(FuelReportItem::getUsed).toList();
    }

    @Test
    public void testShortUsesAreHoursByRate() {
        // El 25 y el 27 de diciembre de 2026 del generador, y otros usos cortos: el sensor baja un escalón en el
        // cuarto uso y eso ya se había mostrado.
        assertEquals(List.of(51.3, 0.0, 9.0, 4.5, 4.5), used(
                use(1.7, 51.3), use(0, 0), use(0.3, 0), use(0.15, 12.8), use(0.15, 0)));
    }

    @Test
    public void testRateComesFromEarlierUses() {
        // El 25 el sensor midió 51.3 L en 1.7 h: el 27 sale solo. Un uso de después no cambia los días pasados.
        List<FuelReportItem> items = List.of(use(0.3, 0), use(1.7, 51.3), use(0.3, 0), use(2, 100), use(0.3, 0));
        for (int i = 0; i < items.size(); i++) {
            FuelReportItem item = items.get(i);
            item.setDay(new Date(at("2026-12-24T00:00:00Z").getTime() + i * 86_400_000L));
            item.setIgnitionKnown(true);
            item.setRate(0);
        }
        FuelReportProvider.learn(items);
        FuelReportProvider.estimate(items);
        assertEquals(0, items.get(0).getUsed()); // antes del primer uso largo no se sabe
        assertEquals(51.3 / 2, items.get(2).getRate(), 0.01); // las 0.3 h del 24 también cuentan
        assertEquals(51.3, items.get(2).getRateLiters());
        assertTrue(items.get(2).getEstimated());
        assertTrue(items.get(4).getRate() > items.get(2).getRate());
        items.get(2).hideCalculation();
        assertEquals(0, items.get(2).getRate());
        assertEquals(0, items.get(2).getRateLiters());
        // el último uso medido ya es muy viejo
        items.get(4).setDay(at("2027-03-15T00:00:00Z"));
        items.get(4).setRate(0);
        FuelReportProvider.learn(items);
        assertEquals(0, items.get(4).getRate());
    }

    @Test
    public void testLongUseDiscountsWhatWasAlreadyShown() {
        assertEquals(List.of(9.0, 51.2), used(use(0.3, 0), use(2, 60.2)));
        // el sensor manda si un uso corto bajó mucho más de lo esperado (otra carga conectada)
        assertEquals(List.of(38.4), used(use(0.3, 38.4)));
    }

    @Test
    public void testSensorThatDoesNotDropDoesNotEatLongUses() {
        // diez usos cortos sin que baje nada: lo pendiente no pasa de un escalón
        FuelReportItem[] items = new FuelReportItem[11];
        for (int i = 0; i < 10; i++) {
            items[i] = use(0.3, 0);
        }
        items[10] = use(2, 64.0);
        assertEquals(51.2, used(items).get(10));
        // tanque por encima de lo calibrado: el sensor no ve la baja
        assertEquals(List.of(60.0), used(use(2, 0)));
    }

    @Test
    public void testWithoutRateNothingIsInvented() {
        FuelReportItem item = use(0.3, 0);
        item.setRate(0);
        assertEquals(List.of(0.0), used(item));
        assertFalse(item.getEstimated());
    }

    @Test
    public void testChangesSheetAddsUpToTheDay() throws Exception {
        // El contador dice 100 L; el aviso salió a los 60 L y la pérdida de 10 L no llegó a avisar.
        FuelReportItem day = new FuelReportItem();
        day.setDeviceId(1);
        day.setDay(at("2026-12-01T00:00:00Z"));
        day.setLoaded(100);
        day.setLost(10);
        day.getLoads().add(new FuelReportItem.Change(at("2026-12-01T09:00:00Z"), 200, 260));
        List<FuelReportExcel.Unit> units = List.of(
                new FuelReportExcel.Unit(1, "Generador", "Apagado", 526, 15, true, true, false));
        try (XSSFWorkbook workbook = excel(FuelReportExcel.Measure.LITERS, units, List.of(day),
                "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z", "2026-12-05T00:00:00Z")) {
            Sheet changes = workbook.getSheet("Cargas y pérdidas");
            assertEquals(60, changes.getRow(3).getCell(3).getNumericCellValue());
            assertEquals(40, changes.getRow(4).getCell(3).getNumericCellValue());
            assertEquals(10, changes.getRow(5).getCell(3).getNumericCellValue());
        }
    }

    @Test
    public void testPercentWithoutCapacityIsEmpty() {
        assertNull(FuelReportExcel.convert(100, 0, FuelReportExcel.Measure.PERCENT));
        assertEquals(25.0, FuelReportExcel.convert(100, 400, FuelReportExcel.Measure.PERCENT));
    }

}
