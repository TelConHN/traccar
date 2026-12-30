/*
 * Copyright 2026 TelConHN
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
package org.traccar.reports;

import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.ClientAnchor;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.PrintSetup;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.util.Units;
import org.apache.poi.xssf.usermodel.XSSFClientAnchor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.traccar.reports.model.FuelReportItem;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// El Excel del informe de Combustible, pensado para imprimirse: Resumen (logo, totales, una fila por unidad y notas),
// Día por día (todos los días del periodo, también los que no tienen datos) y Cargas y pérdidas. Números, fechas y
// horas van como valores de Excel, no como texto. En rojo solo la celda del problema.
public final class FuelReportExcel {

    public static final double LITERS_PER_GALLON = 3.785411784;

    private static final String NO_LOADS = "Sin medición";
    // Sigue siendo un número de Excel; solo se ve el «≈» de lo calculado con las horas trabajadas.
    private static final String ABOUT = "\"≈ \"#,##0.0";
    private static final String ABOUT_NOTE = "≈ calculado con el tiempo que trabajó.";
    private static final Locale SPANISH = Locale.of("es");

    // Lo que hace falta de cada unidad además de sus días. loadsKnown: se pueden medir sus cargas (calibrada, o con
    // el aviso de carga encendido); si no, un 0 no quiere decir que no cargó.
    public record Unit(long deviceId, String name, String state, double capacity, double lowThreshold,
            boolean calibrated, boolean loadsKnown, boolean demo) {
    }

    public enum Measure { LITERS, GALLONS, PERCENT }

    private FuelReportExcel() {
    }

    public static Measure measure(String value) {
        if ("gal".equals(value)) {
            return Measure.GALLONS;
        } else if ("pct".equals(value)) {
            return Measure.PERCENT;
        }
        return Measure.LITERS;
    }

    private static String unitLabel(Measure measure) {
        return switch (measure) {
            case GALLONS -> "gal";
            case PERCENT -> "%";
            default -> "L";
        };
    }

    // null cuando se pide % y no se conoce la capacidad: mejor una celda vacía que un número inventado.
    static Double convert(double liters, double capacity, Measure measure) {
        return switch (measure) {
            case GALLONS -> Math.round(liters / LITERS_PER_GALLON * 10) / 10.0;
            case PERCENT -> capacity > 0 ? Math.round(liters / capacity * 1000) / 10.0 : null;
            default -> Math.round(liters * 10) / 10.0;
        };
    }

    private static final class Styles {
        private final CellStyle title;
        private final CellStyle subtitle;
        private final CellStyle header;
        private final CellStyle text;
        private final CellStyle number;
        private final CellStyle about;
        private final CellStyle totalAbout;
        private final CellStyle kpiAbout;
        private final CellStyle date;
        private final CellStyle dateTime;
        private final CellStyle time;
        private final CellStyle duration;
        private final CellStyle textRed;
        private final CellStyle numberRed;
        private final CellStyle total;
        private final CellStyle totalNumber;
        private final CellStyle totalDuration;
        private final CellStyle kpiLabel;
        private final CellStyle kpiNumber;
        private final CellStyle kpiDuration;
        private final CellStyle note;

        private final XSSFWorkbook workbook;

        Styles(XSSFWorkbook workbook) {
            this.workbook = workbook;

            title = fill(workbook.createCellStyle(), IndexedColors.DARK_BLUE);
            title.setFont(font(16, true, IndexedColors.WHITE));
            title.setVerticalAlignment(VerticalAlignment.CENTER);
            subtitle = fill(workbook.createCellStyle(), IndexedColors.PALE_BLUE);

            header = fill(workbook.createCellStyle(), IndexedColors.GREY_25_PERCENT);
            header.setFont(font(11, true, IndexedColors.BLACK));
            header.setBorderBottom(BorderStyle.THIN);
            header.setVerticalAlignment(VerticalAlignment.CENTER);
            header.setWrapText(true);

            text = workbook.createCellStyle();
            text.setVerticalAlignment(VerticalAlignment.CENTER);
            text.setWrapText(true);
            number = right(text, "#,##0.0");
            about = right(text, ABOUT);
            date = right(text, "[$-480A]ddd d mmm yyyy");
            date.setAlignment(HorizontalAlignment.LEFT);
            dateTime = right(text, "[$-480A]d mmm yyyy hh:mm");
            dateTime.setAlignment(HorizontalAlignment.LEFT);
            time = right(text, "hh:mm");
            duration = right(text, "[h]:mm");

            textRed = red(text);
            numberRed = red(number);

            total = workbook.createCellStyle();
            total.cloneStyleFrom(header);
            totalNumber = right(header, "#,##0.0");
            totalAbout = right(header, ABOUT);
            totalDuration = right(header, "[h]:mm");

            kpiLabel = fill(workbook.createCellStyle(), IndexedColors.LIGHT_YELLOW);
            kpiLabel.setAlignment(HorizontalAlignment.CENTER);
            kpiNumber = right(kpiLabel, "#,##0.0");
            kpiNumber.setFont(font(16, true, IndexedColors.BLACK));
            kpiNumber.setAlignment(HorizontalAlignment.CENTER);
            kpiAbout = right(kpiNumber, ABOUT);
            kpiAbout.setAlignment(HorizontalAlignment.CENTER);
            kpiDuration = right(kpiNumber, "[h]:mm");
            kpiDuration.setAlignment(HorizontalAlignment.CENTER);

            note = workbook.createCellStyle();
            note.setWrapText(true);
            note.setVerticalAlignment(VerticalAlignment.TOP);
        }

        private Font font(int size, boolean bold, IndexedColors color) {
            Font font = workbook.createFont();
            font.setFontHeightInPoints((short) size);
            font.setBold(bold);
            font.setColor(color.getIndex());
            return font;
        }

        private static CellStyle fill(CellStyle style, IndexedColors color) {
            style.setFillForegroundColor(color.getIndex());
            style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            return style;
        }

        private CellStyle right(CellStyle base, String format) {
            CellStyle style = workbook.createCellStyle();
            style.cloneStyleFrom(base);
            style.setDataFormat(workbook.createDataFormat().getFormat(format));
            style.setAlignment(HorizontalAlignment.RIGHT);
            return style;
        }

        private CellStyle red(CellStyle base) {
            CellStyle style = workbook.createCellStyle();
            style.cloneStyleFrom(base);
            style.setFont(font(11, true, IndexedColors.DARK_RED));
            return fill(style, IndexedColors.ROSE);
        }
    }

    private record Column(String name, int width) {
    }

    private static Sheet sheet(XSSFWorkbook workbook, Styles styles, String name, String heading, List<String> info,
            List<Column> columns, int headerRow) {
        Sheet sheet = workbook.createSheet(name);
        PrintSetup print = sheet.getPrintSetup();
        print.setLandscape(true);
        print.setPaperSize(PrintSetup.LETTER_PAPERSIZE);
        sheet.setFitToPage(true);
        print.setFitWidth((short) 1);
        print.setFitHeight((short) 0);
        sheet.getFooter().setLeft("TelConHN · Informe de combustible");
        sheet.getFooter().setRight("Página &P de &N");

        int last = columns.size() - 1;
        for (int r = 0; r <= info.size(); r++) {
            Row row = sheet.createRow(r);
            CellStyle style = r == 0 ? styles.title : styles.subtitle;
            for (int i = 0; i <= last; i++) {
                row.createCell(i).setCellStyle(style);
            }
            row.getCell(0).setCellValue(r == 0 ? heading : info.get(r - 1));
            row.setHeightInPoints(r == 0 ? 30 : 17);
            sheet.addMergedRegion(new CellRangeAddress(r, r, 0, last));
        }
        Row header = sheet.createRow(headerRow);
        header.setHeightInPoints(32);
        for (int i = 0; i <= last; i++) {
            put(header, i, columns.get(i).name(), styles.header);
            sheet.setColumnWidth(i, columns.get(i).width() * 256);
        }
        sheet.createFreezePane(0, headerRow + 1);
        // El encabezado sale en todas las páginas impresas.
        sheet.setRepeatingRows(new CellRangeAddress(headerRow, headerRow, -1, -1));
        return sheet;
    }

    private static void put(Row row, int column, Object value, CellStyle style) {
        Cell cell = row.createCell(column);
        if (value instanceof Number number) {
            cell.setCellValue(number.doubleValue());
        } else if (value instanceof LocalDate date) {
            cell.setCellValue(date);
        } else if (value instanceof LocalDateTime dateTime) {
            cell.setCellValue(dateTime);
        } else if (value != null) {
            cell.setCellValue(value.toString());
        }
        cell.setCellStyle(style);
    }

    private static void logo(XSSFWorkbook workbook, Sheet sheet, int column) throws IOException {
        try (InputStream stream = FuelReportExcel.class.getResourceAsStream("logo.png")) {
            if (stream == null) {
                return;
            }
            int picture = workbook.addPicture(stream.readAllBytes(), Workbook.PICTURE_TYPE_PNG);
            int margin = Units.toEMU(2);
            int size = Units.toEMU(60);
            XSSFClientAnchor anchor = new XSSFClientAnchor(margin, margin, margin + size, Units.toEMU(15),
                    column, 0, column, 2);
            anchor.setAnchorType(ClientAnchor.AnchorType.MOVE_DONT_RESIZE);
            sheet.createDrawingPatriarch().createPicture(anchor, picture);
        }
    }

    private static double days(long millis) {
        return Math.round(millis / 60000.0) / 1440.0;
    }

    static String zoneLabel(ZoneId zone) {
        return "America/Tegucigalpa".equals(zone.getId()) ? "Hora de Honduras" : "Zona horaria: " + zone.getId();
    }

    public static void write(OutputStream output, String client, Date from, Date to, Date now, ZoneId zone,
            Measure measure, List<Unit> units, Collection<FuelReportItem> items) throws IOException {

        String unit = unitLabel(measure);
        // Para lo que se suma entre tanques distintos un % no sirve: ahí van litros.
        Measure flow = measure == Measure.PERCENT ? Measure.LITERS : measure;
        String flowUnit = unitLabel(flow);
        boolean ongoing = to.after(now);
        String generated = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", SPANISH).withZone(zone)
                .format(now.toInstant());
        String who = "Cliente: " + client + "  ·  Periodo: " + period(from, to, zone)
                + (ongoing ? " (hoy va incompleto)" : "");
        String details = "Cantidades en " + (measure == Measure.GALLONS ? "galones" : "litros")
                + (measure == Measure.PERCENT ? ", niveles en % del tanque" : "")
                + "  ·  " + zoneLabel(zone) + "  ·  Generado: " + generated;

        List<LocalDate> calendar = new ArrayList<>();
        LocalDate end = to.toInstant().minusMillis(1).atZone(zone).toLocalDate();
        for (LocalDate day = from.toInstant().atZone(zone).toLocalDate(); !day.isAfter(end); day = day.plusDays(1)) {
            calendar.add(day);
        }
        Map<Long, Map<LocalDate, FuelReportItem>> byDevice = new HashMap<>();
        for (FuelReportItem item : items) {
            byDevice.computeIfAbsent(item.getDeviceId(), k -> new LinkedHashMap<>())
                    .put(item.getDay().toInstant().atZone(zone).toLocalDate(), item);
        }

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Styles styles = new Styles(workbook);
            List<String> info = List.of(who, details);
            writeSummary(workbook, styles, info, unit, flowUnit, measure, flow, ongoing, units, byDevice,
                    calendar.size());
            writeDaily(workbook, styles, info, flowUnit, flow, zone, units, byDevice, calendar);
            writeChanges(workbook, styles, info, flowUnit, flow, zone, units, byDevice);
            workbook.write(output);
        }
    }

    private static void writeSummary(XSSFWorkbook workbook, Styles styles, List<String> info, String unit,
            String flowUnit, Measure measure, Measure flow, boolean ongoing, List<Unit> units,
            Map<Long, Map<LocalDate, FuelReportItem>> byDevice, int periodDays) throws IOException {

        List<Column> columns = new ArrayList<>(List.of(
                new Column("Unidad", 28), new Column("Tanque (" + flowUnit + ")", 12),
                new Column("Trabajó (h:min)", 12),
                new Column("Gastó (" + flowUnit + ")", 12), new Column("Cargó (" + flowUnit + ")", 12),
                new Column("Pérdidas (" + flowUnit + ")", 12),
                new Column((ongoing ? "Tiene (" : "Cerró (") + unit + ")", 12),
                new Column("Días con datos", 12), new Column("Datos", 26)));
        if (ongoing) {
            columns.add(new Column("Estado ahora", 14));
        }
        columns.add(new Column("", 11)); // el logo, arriba a la derecha
        Sheet sheet = sheet(workbook, styles, "Resumen", "Informe de combustible", info, columns, 7);
        int logoColumn = columns.size() - 1;
        sheet.getRow(7).removeCell(sheet.getRow(7).getCell(logoColumn));
        logo(workbook, sheet, logoColumn);

        // Las demostraciones no son combustible del cliente: solo suman si no hay otra cosa.
        boolean onlyDemo = units.stream().allMatch(Unit::demo);
        double totalLoaded = 0;
        double totalUsed = 0;
        double totalLost = 0;
        boolean totalAbout = false;
        long totalEngine = 0;
        int counted = 0;
        boolean ignition = false;
        int r = 8;
        for (Unit u : units) {
            List<FuelReportItem> days = new ArrayList<>(byDevice.getOrDefault(u.deviceId(), Map.of()).values());
            Row row = sheet.createRow(r++);
            put(row, 0, u.demo() ? u.name() + " · demostración" : u.name(), styles.text);
            put(row, 1, u.capacity() > 0 ? convert(u.capacity(), 0, flow) : "No se sabe", styles.number);
            if (ongoing) {
                put(row, 9, u.state(), styles.text);
            }
            put(row, 7, days.size() + " de " + periodDays, days.size() < periodDays ? styles.textRed : styles.text);
            if (days.isEmpty()) {
                for (int i = 2; i <= 6; i++) {
                    put(row, i, null, styles.text);
                }
                put(row, 8, "Sin datos en el periodo", styles.text);
                continue;
            }
            double loaded = days.stream().mapToDouble(FuelReportItem::getLoaded).sum();
            double used = days.stream().mapToDouble(FuelReportItem::getUsed).sum();
            double lost = days.stream().mapToDouble(FuelReportItem::getLost).sum();
            boolean about = days.stream().anyMatch(FuelReportItem::getEstimated);
            long engine = days.stream().mapToLong(FuelReportItem::getEngineTime).sum();
            boolean known = days.stream().anyMatch(FuelReportItem::getIgnitionKnown);
            double closing = days.get(days.size() - 1).getEndFuel();
            boolean low = u.capacity() > 0 && closing / u.capacity() * 100 < u.lowThreshold();

            put(row, 2, known ? days(engine) : "Sin dato", styles.duration);
            put(row, 3, convert(used, 0, flow), about ? styles.about : styles.number);
            put(row, 4, u.loadsKnown() || loaded > 0 ? convert(loaded, 0, flow) : NO_LOADS, styles.number);
            put(row, 5, convert(lost, 0, flow), lost > 0 ? styles.numberRed : styles.number);
            put(row, 6, convert(closing, u.capacity(), measure), low ? styles.numberRed : styles.number);
            List<String> quality = new ArrayList<>();
            if (low) {
                quality.add("Combustible bajo");
            }
            if (!u.calibrated()) {
                quality.add("Sin calibrar");
            }
            if (days.size() < periodDays) {
                quality.add("Faltan días");
            }
            put(row, 8, quality.isEmpty() ? "Completo" : String.join(" · ", quality), styles.text);
            row.setHeightInPoints(quality.size() > 1 ? 32 : 17);

            if (onlyDemo || !u.demo()) {
                totalLoaded += loaded;
                totalUsed += used;
                totalAbout |= about;
                totalLost += lost;
                totalEngine += engine;
                ignition |= known;
                counted++;
            }
        }
        sheet.setAutoFilter(new CellRangeAddress(7, Math.max(7, r - 1), 0, ongoing ? 9 : 8));
        Row total = sheet.createRow(r++);
        for (int i = 0; i < logoColumn; i++) {
            put(total, i, null, styles.total);
        }
        put(total, 0, counted < units.size() && !onlyDemo ? "Total (sin demostración)" : "Total", styles.total);
        put(total, 2, ignition ? days(totalEngine) : "Sin dato", styles.totalDuration);
        put(total, 3, convert(totalUsed, 0, flow), totalAbout ? styles.totalAbout : styles.totalNumber);
        put(total, 4, convert(totalLoaded, 0, flow), styles.totalNumber);
        put(total, 5, convert(totalLost, 0, flow), styles.totalNumber);

        Row labels = sheet.createRow(4);
        Row values = sheet.createRow(5);
        values.setHeightInPoints(26);
        Object[][] kpis = {
            {"Gastó (" + flowUnit + ")", convert(totalUsed, 0, flow),
                totalAbout ? styles.kpiAbout : styles.kpiNumber, 0, 0},
            {"Trabajó (h:min)", ignition ? days(totalEngine) : "Sin dato", styles.kpiDuration, 1, 2},
            {"Cargó (" + flowUnit + ")", convert(totalLoaded, 0, flow), styles.kpiNumber, 3, 4},
            {"Pérdidas (" + flowUnit + ")", convert(totalLost, 0, flow),
                totalLost > 0 ? centered(workbook, styles.numberRed) : styles.kpiNumber, 5, 6},
            {"Unidades", String.valueOf(counted), styles.kpiNumber, 7, 8},
        };
        for (Object[] kpi : kpis) {
            int first = (int) kpi[3];
            int last = (int) kpi[4];
            for (int i = first; i <= last; i++) {
                put(labels, i, null, styles.kpiLabel);
                put(values, i, null, (CellStyle) kpi[2]);
            }
            put(labels, first, kpi[0], styles.kpiLabel);
            put(values, first, kpi[1], (CellStyle) kpi[2]);
            if (last > first) {
                sheet.addMergedRegion(new CellRangeAddress(4, 4, first, last));
                sheet.addMergedRegion(new CellRangeAddress(5, 5, first, last));
            }
        }

        if (totalAbout) {
            Row row = sheet.createRow(r + 1);
            put(row, 0, ABOUT_NOTE, styles.note);
            sheet.addMergedRegion(new CellRangeAddress(r + 1, r + 1, 0, logoColumn - 1));
        }
    }

    private static CellStyle centered(XSSFWorkbook workbook, CellStyle base) {
        CellStyle style = workbook.createCellStyle();
        style.cloneStyleFrom(base);
        style.setAlignment(HorizontalAlignment.CENTER);
        return style;
    }

    private static void writeDaily(XSSFWorkbook workbook, Styles styles, List<String> info,
            String flowUnit, Measure flow, ZoneId zone, List<Unit> units,
            Map<Long, Map<LocalDate, FuelReportItem>> byDevice, List<LocalDate> calendar) {

        Sheet sheet = sheet(workbook, styles, "Día por día", "Combustible día por día", info, Arrays.asList(
                new Column("Unidad", 28), new Column("Día", 18), new Column("Trabajó (h:min)", 11),
                new Column("Gastó (" + flowUnit + ")", 11), new Column("Cargó (" + flowUnit + ")", 11),
                new Column("Pérdida (" + flowUnit + ")", 11), new Column("Primer encendido", 11),
                new Column("Último apagado", 11), new Column("Veces que encendió", 11),
                new Column("Nota", 24)), 4);
        int r = 5;
        for (Unit u : units) {
            Map<LocalDate, FuelReportItem> days = byDevice.getOrDefault(u.deviceId(), Map.of());
            for (LocalDate date : calendar) {
                Row row = sheet.createRow(r++);
                put(row, 0, u.name(), styles.text);
                put(row, 1, date, styles.date);
                FuelReportItem day = days.get(date);
                if (day == null) {
                    for (int i = 2; i <= 8; i++) {
                        put(row, i, null, styles.text);
                    }
                    put(row, 9, "Sin datos ese día", styles.text);
                    continue;
                }
                List<FuelReportItem.Segment> segments = day.getSegments();
                put(row, 3, convert(day.getUsed(), 0, flow), day.getEstimated() ? styles.about : styles.number);
                put(row, 4, u.loadsKnown() || day.getLoaded() > 0
                        ? convert(day.getLoaded(), 0, flow) : NO_LOADS, styles.number);
                put(row, 5, convert(day.getLost(), 0, flow), day.getLost() > 0 ? styles.numberRed : styles.number);
                if (!day.getIgnitionKnown()) {
                    put(row, 2, "Sin dato", styles.text);
                    for (int i = 6; i <= 8; i++) {
                        put(row, i, null, styles.text);
                    }
                } else {
                    put(row, 2, days(day.getEngineTime()), styles.duration);
                    put(row, 6, segments.isEmpty() ? null
                            : timeOfDay(segments.get(0).getStart(), zone), styles.time);
                    put(row, 7, segments.isEmpty() ? null
                            : lastOff(segments.get(segments.size() - 1), date, zone), styles.time);
                    put(row, 8, segments.size(), styles.text);
                }
                put(row, 9, day.getLost() > 0 ? "Bajó de golpe: revisar" : null, styles.text);
            }
        }
        sheet.setAutoFilter(new CellRangeAddress(4, Math.max(4, r - 1), 0, 9));
    }

    private static double timeOfDay(Date time, ZoneId zone) {
        return time.toInstant().atZone(zone).toLocalTime().toSecondOfDay() / 86400.0;
    }

    private static Object lastOff(FuelReportItem.Segment segment, LocalDate day, ZoneId zone) {
        if (segment.getOpen()) {
            return "sigue";
        }
        if (segment.getEnd().toInstant().atZone(zone).toLocalDate().isAfter(day)) {
            return "siguió";
        }
        return timeOfDay(segment.getEnd(), zone);
    }

    private static void writeChanges(XSSFWorkbook workbook, Styles styles, List<String> info,
            String flowUnit, Measure flow, ZoneId zone, List<Unit> units,
            Map<Long, Map<LocalDate, FuelReportItem>> byDevice) {

        Sheet sheet = sheet(workbook, styles, "Cargas y pérdidas", "Cargas y pérdidas", info, List.of(
                new Column("Fecha y hora", 22), new Column("Unidad", 28), new Column("Qué pasó", 14),
                new Column("Cantidad (" + flowUnit + ")", 14), new Column("Nota", 50)), 4);
        int r = 5;
        for (Unit u : units) {
            for (Map.Entry<LocalDate, FuelReportItem> entry
                    : byDevice.getOrDefault(u.deviceId(), Map.of()).entrySet()) {
                FuelReportItem day = entry.getValue();
                r = writeKind(sheet, styles, r, u, entry.getKey(), day.getLoads(), day.getLoaded(), false, flow, zone);
                r = writeKind(sheet, styles, r, u, entry.getKey(), day.getDrops(), day.getLost(), true, flow, zone);
            }
        }
        if (r == 5) {
            put(sheet.createRow(r), 0, "Sin cargas ni pérdidas en el periodo", styles.note);
            sheet.addMergedRegion(new CellRangeAddress(r, r, 0, 4));
        } else {
            sheet.setAutoFilter(new CellRangeAddress(4, r - 1, 0, 4));
        }
    }

    // Una fila por aviso, y otra con lo que falta para el total del día: el aviso sale al pasar el límite, no al
    // terminar, y un cambio menor que el límite no avisa. Así esta hoja suma lo mismo que las otras dos.
    private static int writeKind(Sheet sheet, Styles styles, int start, Unit unit, LocalDate day,
            List<FuelReportItem.Change> changes, double total, boolean drop, Measure flow, ZoneId zone) {
        int r = start;
        String label = drop ? "Pérdida" : "Carga";
        CellStyle number = drop ? styles.numberRed : styles.number;
        CellStyle text = drop ? styles.textRed : styles.text;
        double rest = total;
        for (FuelReportItem.Change change : changes) {
            double amount = Math.min(Math.abs(change.getAfter() - change.getBefore()), rest);
            rest -= amount;
            Row row = sheet.createRow(r++);
            put(row, 0, change.getTime().toInstant().atZone(zone).toLocalDateTime(), styles.dateTime);
            put(row, 1, unit.name(), styles.text);
            put(row, 2, label, text);
            put(row, 3, convert(amount, 0, flow), number);
            put(row, 4, null, styles.text);
        }
        if (rest >= FuelReportProvider.MIN_ADJUSTED) {
            Row row = sheet.createRow(r++);
            put(row, 0, day, styles.date);
            put(row, 1, unit.name(), styles.text);
            put(row, 2, label, text);
            put(row, 3, convert(rest, 0, flow), number);
            put(row, 4, changes.isEmpty() ? "No llegó al límite para avisar; sin hora exacta"
                    : "Lo que siguió después del aviso", styles.text);
        }
        return r;
    }

    // Para mostrar el periodo en el encabezado.
    public static String period(Date from, Date to, ZoneId zone) {
        DateTimeFormatter format = DateTimeFormatter.ofPattern("d MMM yyyy", SPANISH).withZone(zone);
        String first = format.format(from.toInstant());
        String last = format.format(to.toInstant().minusSeconds(1));
        return first.equals(last) ? first : first + " al " + last;
    }

}
