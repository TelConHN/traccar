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
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.PrintSetup;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.util.Units;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFClientAnchor;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFRichTextString;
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
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// El Excel del informe de Combustible, pensado para imprimirse: Resumen (logo, totales, una fila por unidad y notas),
// Día por día (todos los días del periodo, también los que no tienen datos) y Cargas y pérdidas. Números, fechas y
// horas van como valores de Excel, no como texto. En rojo solo la celda del problema.
// El diseño es el de los demás Excel de la plataforma (traccar-web/src/common/util/excelReport.js): si cambia uno,
// cambia el otro. El PDF se dibuja leyendo este archivo (traccar-web/src/reports/common/fuelPdf.js): cuenta con las
// filas del Resumen (cifras tres filas arriba del encabezado), el encabezado repetido, el filtro y el rojo.
public final class FuelReportExcel {

    public static final double LITERS_PER_GALLON = 3.785411784;

    private static final String BLACK = "000000";
    private static final String DARK = "333333";
    private static final String YELLOW = "FFC800";
    private static final String GREY = "666666";
    private static final String LIGHT = "F2F2F2";
    private static final String LINE = "D9D9D9";
    private static final String RED = "C00000";

    private static final int SUMMARY_HEADER = 10;
    private static final int DETAIL_HEADER = 2;

    private static final String NO_DATA = "Sin dato";
    private static final String NO_LOADS = "Sin medición";
    // Sigue siendo un número de Excel; solo se ve el «≈» de lo calculado con las horas trabajadas.
    private static final String ABOUT = "\"≈ \"#,##0.0";
    private static final String ABOUT_NOTE = "≈ calculado con el tiempo que trabajó.";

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
        private final XSSFCellStyle title;
        private final XSSFCellStyle subtitle;
        private final XSSFCellStyle context;
        private final XSSFCellStyle line;
        private final XSSFCellStyle header;
        private final XSSFCellStyle headerNext;
        private final XSSFCellStyle headerRight;
        private final XSSFCellStyle headerCenter;
        private final XSSFCellStyle text;
        private final XSSFCellStyle textNext;
        private final XSSFCellStyle missing;
        private final XSSFCellStyle number;
        private final XSSFCellStyle count;
        private final XSSFCellStyle about;
        private final XSSFCellStyle date;
        private final XSSFCellStyle dateTime;
        private final XSSFCellStyle time;
        private final XSSFCellStyle duration;
        private final XSSFCellStyle days;
        private final XSSFCellStyle daysRed;
        private final XSSFCellStyle textRed;
        private final XSSFCellStyle numberRed;
        private final XSSFCellStyle total;
        private final XSSFCellStyle totalNumber;
        private final XSSFCellStyle totalAbout;
        private final XSSFCellStyle totalDuration;
        private final XSSFCellStyle kpiLabel;
        private final XSSFCellStyle kpiNumber;
        private final XSSFCellStyle kpiAbout;
        private final XSSFCellStyle kpiCount;
        private final XSSFCellStyle kpiDuration;
        private final XSSFCellStyle kpiMissing;
        private final XSSFCellStyle kpiRed;
        private final XSSFCellStyle note;

        private final XSSFWorkbook workbook;

        Styles(XSSFWorkbook workbook) {
            this.workbook = workbook;

            title = style(18, true, BLACK, HorizontalAlignment.RIGHT);
            subtitle = style(11, false, GREY, HorizontalAlignment.RIGHT);
            context = style(10, false, BLACK, HorizontalAlignment.LEFT);
            line = fill(workbook.createCellStyle(), YELLOW);

            header = fill(style(10, true, "FFFFFF", HorizontalAlignment.LEFT), DARK);
            // Con sangría, para que un texto no quede pegado al número de la columna anterior.
            headerNext = like(header, null, HorizontalAlignment.LEFT);
            headerNext.setIndention((short) 1);
            headerRight = like(header, null, HorizontalAlignment.RIGHT);
            headerCenter = like(header, null, HorizontalAlignment.CENTER);

            text = style(10, false, BLACK, HorizontalAlignment.LEFT);
            text.setVerticalAlignment(VerticalAlignment.TOP);
            text.setBorderBottom(BorderStyle.THIN);
            text.setBottomBorderColor(color(LINE));
            textNext = like(text, null, HorizontalAlignment.LEFT);
            textNext.setIndention((short) 1);
            missing = like(text, null, HorizontalAlignment.RIGHT);
            missing.setFont(font(10, false, GREY));
            number = like(text, "#,##0.0", HorizontalAlignment.RIGHT);
            count = like(text, "#,##0", HorizontalAlignment.RIGHT);
            about = like(text, ABOUT, HorizontalAlignment.RIGHT);
            date = like(text, "[$-480A]ddd dd/mm/yyyy", HorizontalAlignment.CENTER);
            dateTime = like(text, "dd/mm/yyyy hh:mm", HorizontalAlignment.CENTER);
            time = like(text, "hh:mm", HorizontalAlignment.CENTER);
            duration = like(text, "[h]:mm", HorizontalAlignment.RIGHT);
            textRed = like(textNext, null, HorizontalAlignment.LEFT);
            textRed.setFont(font(10, true, RED));
            days = like(text, null, HorizontalAlignment.CENTER);
            daysRed = like(textRed, null, HorizontalAlignment.CENTER);
            numberRed = like(number, null, HorizontalAlignment.RIGHT);
            numberRed.setFont(font(10, true, RED));

            total = fill(style(10, true, BLACK, HorizontalAlignment.LEFT), LIGHT);
            total.setBorderTop(BorderStyle.MEDIUM);
            total.setTopBorderColor(color(DARK));
            totalNumber = like(total, "#,##0.0", HorizontalAlignment.RIGHT);
            totalAbout = like(total, ABOUT, HorizontalAlignment.RIGHT);
            totalDuration = like(total, "[h]:mm", HorizontalAlignment.RIGHT);

            kpiLabel = fill(style(9, false, GREY, HorizontalAlignment.CENTER), LIGHT);
            kpiNumber = fill(style(18, true, BLACK, HorizontalAlignment.CENTER), LIGHT);
            kpiNumber.setDataFormat(format("#,##0.0"));
            kpiAbout = like(kpiNumber, ABOUT, HorizontalAlignment.CENTER);
            kpiCount = like(kpiNumber, "#,##0", HorizontalAlignment.CENTER);
            kpiDuration = like(kpiNumber, "[h]:mm", HorizontalAlignment.CENTER);
            kpiMissing = like(kpiNumber, null, HorizontalAlignment.CENTER);
            kpiMissing.setFont(font(11, true, BLACK));
            kpiRed = like(kpiNumber, null, HorizontalAlignment.CENTER);
            kpiRed.setFont(font(18, true, RED));

            note = style(9, false, GREY, HorizontalAlignment.LEFT);
        }

        private static XSSFColor color(String rgb) {
            return new XSSFColor(HexFormat.of().parseHex(rgb), null);
        }

        private short format(String format) {
            return workbook.createDataFormat().getFormat(format);
        }

        private XSSFFont font(int size, boolean bold, String rgb) {
            XSSFFont font = workbook.createFont();
            font.setFontHeightInPoints((short) size);
            font.setBold(bold);
            font.setColor(color(rgb));
            return font;
        }

        private XSSFCellStyle style(int size, boolean bold, String rgb, HorizontalAlignment side) {
            XSSFCellStyle style = workbook.createCellStyle();
            style.setFont(font(size, bold, rgb));
            style.setAlignment(side);
            style.setVerticalAlignment(VerticalAlignment.CENTER);
            style.setWrapText(true);
            return style;
        }

        private static XSSFCellStyle fill(XSSFCellStyle style, String rgb) {
            style.setFillForegroundColor(color(rgb));
            style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            return style;
        }

        private XSSFCellStyle like(XSSFCellStyle base, String format, HorizontalAlignment side) {
            XSSFCellStyle style = workbook.createCellStyle();
            style.cloneStyleFrom(base);
            style.setAlignment(side);
            if (format != null) {
                style.setDataFormat(format(format));
            }
            return style;
        }
    }

    private enum Side { LEFT, CENTER, RIGHT }

    private record Column(String name, int width, Side side) {
    }

    // `generated` va en el pie de cada hoja.
    private record Heading(String title, String period, String generated, List<String[]> context) {
    }

    private static Sheet sheet(XSSFWorkbook workbook, Heading heading, String name, List<Column> columns) {
        Sheet sheet = workbook.createSheet(name);
        PrintSetup print = sheet.getPrintSetup();
        print.setLandscape(true);
        print.setPaperSize(PrintSetup.LETTER_PAPERSIZE);
        sheet.setFitToPage(true);
        print.setFitWidth((short) 1);
        print.setFitHeight((short) 0);
        sheet.setHorizontallyCenter(true);
        sheet.setDisplayGridlines(false);
        sheet.getFooter().setLeft("&8TelConHN · Confidencial");
        sheet.getFooter().setCenter("&8Generado el " + heading.generated());
        sheet.getFooter().setRight("&8Página &P de &N");
        for (int i = 0; i < columns.size(); i++) {
            sheet.setColumnWidth(i, columns.get(i).width() * 256);
        }
        return sheet;
    }

    // Una fila con un solo texto a todo lo ancho.
    private static Cell wide(Sheet sheet, int index, int columns, float height, CellStyle style) {
        Row row = sheet.createRow(index);
        row.setHeightInPoints(height);
        Cell cell = row.createCell(0);
        cell.setCellStyle(style);
        sheet.addMergedRegion(new CellRangeAddress(index, index, 0, columns - 1));
        return cell;
    }

    private static void yellowLine(Sheet sheet, Styles styles, int index, int columns) {
        Row row = sheet.createRow(index);
        row.setHeightInPoints(3);
        for (int i = 0; i < columns; i++) {
            row.createCell(i).setCellStyle(styles.line);
        }
    }

    private static void header(Sheet sheet, Styles styles, List<Column> columns, int index) {
        Row header = sheet.createRow(index);
        header.setHeightInPoints(32);
        for (int i = 0; i < columns.size(); i++) {
            put(header, i, columns.get(i).name(), switch (columns.get(i).side()) {
                case LEFT -> i == 0 ? styles.header : styles.headerNext;
                case CENTER -> styles.headerCenter;
                case RIGHT -> styles.headerRight;
            });
        }
        // El encabezado sale en todas las páginas impresas.
        sheet.setRepeatingRows(new CellRangeAddress(index, index, -1, -1));
    }

    private static Sheet detail(XSSFWorkbook workbook, Styles styles, Heading heading, String name, String title,
            List<Column> columns) {
        Sheet sheet = sheet(workbook, heading, name, columns);
        XSSFRichTextString text = new XSSFRichTextString();
        text.append(title + "  ", styles.font(13, true, BLACK));
        text.append(heading.period(), styles.font(10, false, GREY));
        wide(sheet, 0, columns.size(), 24, styles.context).setCellValue(text);
        yellowLine(sheet, styles, 1, columns.size());
        header(sheet, styles, columns, DETAIL_HEADER);
        sheet.createFreezePane(0, DETAIL_HEADER + 1);
        return sheet;
    }

    // Lo que falta sale en gris, para que no se confunda con una cantidad.
    private static void putNumber(Row row, int column, Object value, CellStyle style, Styles styles) {
        put(row, column, value, value instanceof String ? styles.missing : style);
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

    private static void logo(XSSFWorkbook workbook, Sheet sheet) throws IOException {
        try (InputStream stream = FuelReportExcel.class.getResourceAsStream("logo.png")) {
            if (stream == null) {
                return;
            }
            int picture = workbook.addPicture(stream.readAllBytes(), Workbook.PICTURE_TYPE_PNG);
            // 168 x 56 px, dentro de la primera columna y de las dos primeras filas (28 y 20 puntos).
            XSSFClientAnchor anchor = new XSSFClientAnchor(Units.pixelToEMU(6), Units.pixelToEMU(4),
                    Units.pixelToEMU(174), Units.pixelToEMU(60) - Units.toEMU(28), 0, 0, 0, 1);
            anchor.setAnchorType(ClientAnchor.AnchorType.DONT_MOVE_AND_RESIZE);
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
        String generated = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(zone).format(now.toInstant());
        String amounts = "en " + (measure == Measure.GALLONS ? "galones" : "litros")
                + (measure == Measure.PERCENT ? ", niveles en % del tanque" : "");
        Heading heading = new Heading("Informe de combustible",
                period(from, to, zone) + (ongoing ? " (hoy va incompleto)" : ""), generated, List.of(
                        new String[] {"Cliente", client},
                        new String[] {"Cantidades", amounts},
                        new String[] {"Generado", generated + " · " + zoneLabel(zone)}));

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
            writeSummary(workbook, styles, heading, unit, flowUnit, measure, flow, ongoing, units, byDevice,
                    calendar.size());
            writeDaily(workbook, styles, heading, flowUnit, flow, zone, units, byDevice, calendar);
            writeChanges(workbook, styles, heading, flowUnit, flow, zone, units, byDevice);
            workbook.write(output);
        }
    }

    private static void writeSummary(XSSFWorkbook workbook, Styles styles, Heading heading, String unit,
            String flowUnit, Measure measure, Measure flow, boolean ongoing, List<Unit> units,
            Map<Long, Map<LocalDate, FuelReportItem>> byDevice, int periodDays) throws IOException {

        List<Column> columns = new ArrayList<>(List.of(
                new Column("Unidad", 28, Side.LEFT), new Column("Tanque (" + flowUnit + ")", 12, Side.RIGHT),
                new Column("Trabajó (h:min)", 12, Side.RIGHT),
                new Column("Gastó (" + flowUnit + ")", 12, Side.RIGHT),
                new Column("Cargó (" + flowUnit + ")", 13, Side.RIGHT),
                new Column("Pérdidas (" + flowUnit + ")", 12, Side.RIGHT),
                new Column((ongoing ? "Tiene (" : "Cerró (") + unit + ")", 12, Side.RIGHT),
                new Column("Días con datos", 12, Side.CENTER), new Column("Datos", 32, Side.LEFT)));
        if (ongoing) {
            columns.add(new Column("Estado ahora", 14, Side.LEFT));
        }
        int width = columns.size();
        Sheet sheet = sheet(workbook, heading, "Resumen", columns);
        wide(sheet, 0, width, 28, styles.title).setCellValue(heading.title());
        wide(sheet, 1, width, 20, styles.subtitle).setCellValue(heading.period());
        yellowLine(sheet, styles, 2, width);
        for (int i = 0; i < heading.context().size(); i++) {
            String[] line = heading.context().get(i);
            XSSFRichTextString text = new XSSFRichTextString();
            text.append(line[0] + ": ", styles.font(10, true, BLACK));
            text.append(line[1], styles.font(10, false, BLACK));
            wide(sheet, 3 + i, width, 15, styles.context).setCellValue(text);
        }
        sheet.createRow(6).setHeightInPoints(8);
        sheet.createRow(9).setHeightInPoints(10);
        header(sheet, styles, columns, SUMMARY_HEADER);
        logo(workbook, sheet);

        // Las demostraciones no son combustible del cliente: solo suman si no hay otra cosa.
        boolean onlyDemo = units.stream().allMatch(Unit::demo);
        double totalLoaded = 0;
        double totalUsed = 0;
        double totalLost = 0;
        boolean totalAbout = false;
        long totalEngine = 0;
        int counted = 0;
        boolean ignition = false;
        int r = SUMMARY_HEADER + 1;
        for (Unit u : units) {
            List<FuelReportItem> days = new ArrayList<>(byDevice.getOrDefault(u.deviceId(), Map.of()).values());
            Row row = sheet.createRow(r++);
            put(row, 0, u.demo() ? u.name() + " · demostración" : u.name(), styles.text);
            putNumber(row, 1, u.capacity() > 0 ? (Object) convert(u.capacity(), 0, flow) : "No se sabe",
                    styles.number, styles);
            if (ongoing) {
                put(row, 9, u.state(), styles.textNext);
            }
            put(row, 7, days.size() + " de " + periodDays, days.size() < periodDays ? styles.daysRed : styles.days);
            if (days.isEmpty()) {
                for (int i = 2; i <= 6; i++) {
                    put(row, i, null, styles.text);
                }
                put(row, 8, "Sin datos en el periodo", styles.textNext);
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

            putNumber(row, 2, known ? (Object) days(engine) : NO_DATA, styles.duration, styles);
            put(row, 3, convert(used, 0, flow), about ? styles.about : styles.number);
            putNumber(row, 4, u.loadsKnown() || loaded > 0 ? (Object) convert(loaded, 0, flow) : NO_LOADS,
                    styles.number, styles);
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
            put(row, 8, quality.isEmpty() ? "Completo" : String.join(" · ", quality), styles.textNext);
            row.setHeightInPoints(quality.size() > 2 ? 28 : 15);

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
        sheet.setAutoFilter(new CellRangeAddress(SUMMARY_HEADER, r - 1, 0, width - 1));
        Row total = sheet.createRow(r++);
        total.setHeightInPoints(20);
        for (int i = 0; i < width; i++) {
            put(total, i, null, styles.total);
        }
        put(total, 0, counted < units.size() && !onlyDemo ? "Total (sin demostración)" : "Total", styles.total);
        put(total, 2, ignition ? (Object) days(totalEngine) : NO_DATA, styles.totalDuration);
        put(total, 3, convert(totalUsed, 0, flow), totalAbout ? styles.totalAbout : styles.totalNumber);
        put(total, 4, convert(totalLoaded, 0, flow), styles.totalNumber);
        put(total, 5, convert(totalLost, 0, flow), styles.totalNumber);

        Row values = sheet.createRow(7);
        values.setHeightInPoints(32);
        Row labels = sheet.createRow(8);
        labels.setHeightInPoints(18);
        Object[][] kpis = {
            {"Gastó (" + flowUnit + ")", convert(totalUsed, 0, flow),
                totalAbout ? styles.kpiAbout : styles.kpiNumber, 0, 0},
            {"Trabajó (h:min)", ignition ? (Object) days(totalEngine) : NO_DATA,
                ignition ? styles.kpiDuration : styles.kpiMissing, 1, 2},
            {"Cargó (" + flowUnit + ")", convert(totalLoaded, 0, flow), styles.kpiNumber, 3, 4},
            {"Pérdidas (" + flowUnit + ")", convert(totalLost, 0, flow),
                totalLost > 0 ? styles.kpiRed : styles.kpiNumber, 5, 6},
            {"Unidades", counted, styles.kpiCount, 7, width - 1},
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
                sheet.addMergedRegion(new CellRangeAddress(7, 7, first, last));
                sheet.addMergedRegion(new CellRangeAddress(8, 8, first, last));
            }
        }

        if (totalAbout) {
            wide(sheet, r + 1, width, 15, styles.note).setCellValue(ABOUT_NOTE);
        }
    }

    private static void writeDaily(XSSFWorkbook workbook, Styles styles, Heading heading,
            String flowUnit, Measure flow, ZoneId zone, List<Unit> units,
            Map<Long, Map<LocalDate, FuelReportItem>> byDevice, List<LocalDate> calendar) {

        Sheet sheet = detail(workbook, styles, heading, "Día por día", "Combustible día por día", List.of(
                new Column("Unidad", 28, Side.LEFT), new Column("Día", 18, Side.CENTER),
                new Column("Trabajó (h:min)", 11, Side.RIGHT),
                new Column("Gastó (" + flowUnit + ")", 11, Side.RIGHT),
                new Column("Cargó (" + flowUnit + ")", 13, Side.RIGHT),
                new Column("Pérdida (" + flowUnit + ")", 11, Side.RIGHT),
                new Column("Primer encendido", 11, Side.CENTER), new Column("Último apagado", 11, Side.CENTER),
                new Column("Veces que encendió", 11, Side.RIGHT), new Column("Nota", 24, Side.LEFT)));
        int r = DETAIL_HEADER + 1;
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
                    put(row, 9, "Sin datos ese día", styles.textNext);
                    continue;
                }
                List<FuelReportItem.Segment> segments = day.getSegments();
                put(row, 3, convert(day.getUsed(), 0, flow), day.getEstimated() ? styles.about : styles.number);
                putNumber(row, 4, u.loadsKnown() || day.getLoaded() > 0
                        ? (Object) convert(day.getLoaded(), 0, flow) : NO_LOADS, styles.number, styles);
                put(row, 5, convert(day.getLost(), 0, flow), day.getLost() > 0 ? styles.numberRed : styles.number);
                if (!day.getIgnitionKnown()) {
                    put(row, 2, NO_DATA, styles.missing);
                    for (int i = 6; i <= 8; i++) {
                        put(row, i, null, styles.text);
                    }
                } else {
                    put(row, 2, days(day.getEngineTime()), styles.duration);
                    put(row, 6, segments.isEmpty() ? null
                            : timeOfDay(segments.get(0).getStart(), zone), styles.time);
                    put(row, 7, segments.isEmpty() ? null
                            : lastOff(segments.get(segments.size() - 1), date, zone), styles.time);
                    put(row, 8, segments.size(), styles.count);
                }
                put(row, 9, day.getLost() > 0 ? "Bajó de golpe: revisar" : null, styles.textNext);
            }
        }
        sheet.setAutoFilter(new CellRangeAddress(DETAIL_HEADER, r - 1, 0, 9));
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

    private static void writeChanges(XSSFWorkbook workbook, Styles styles, Heading heading,
            String flowUnit, Measure flow, ZoneId zone, List<Unit> units,
            Map<Long, Map<LocalDate, FuelReportItem>> byDevice) {

        Sheet sheet = detail(workbook, styles, heading, "Cargas y pérdidas", "Cargas y pérdidas", List.of(
                new Column("Fecha y hora", 22, Side.CENTER), new Column("Unidad", 28, Side.LEFT),
                new Column("Qué pasó", 14, Side.LEFT), new Column("Cantidad (" + flowUnit + ")", 14, Side.RIGHT),
                new Column("Nota", 50, Side.LEFT)));
        int r = DETAIL_HEADER + 1;
        for (Unit u : units) {
            for (Map.Entry<LocalDate, FuelReportItem> entry
                    : byDevice.getOrDefault(u.deviceId(), Map.of()).entrySet()) {
                FuelReportItem day = entry.getValue();
                r = writeKind(sheet, styles, r, u, entry.getKey(), day.getLoads(), day.getLoaded(), false, flow, zone);
                r = writeKind(sheet, styles, r, u, entry.getKey(), day.getDrops(), day.getLost(), true, flow, zone);
            }
        }
        if (r == DETAIL_HEADER + 1) {
            wide(sheet, r, 5, 20, styles.note).setCellValue("Sin cargas ni pérdidas en el periodo");
        } else {
            sheet.setAutoFilter(new CellRangeAddress(DETAIL_HEADER, r - 1, 0, 4));
        }
    }

    // Una fila por aviso, y otra con lo que falta para el total del día: el aviso sale al pasar el límite, no al
    // terminar, y un cambio menor que el límite no avisa. Así esta hoja suma lo mismo que las otras dos.
    private static int writeKind(Sheet sheet, Styles styles, int start, Unit unit, LocalDate day,
            List<FuelReportItem.Change> changes, double total, boolean drop, Measure flow, ZoneId zone) {
        int r = start;
        String label = drop ? "Pérdida" : "Carga";
        CellStyle number = drop ? styles.numberRed : styles.number;
        CellStyle text = drop ? styles.textRed : styles.textNext;
        double rest = total;
        for (FuelReportItem.Change change : changes) {
            double amount = Math.min(Math.abs(change.getAfter() - change.getBefore()), rest);
            rest -= amount;
            Row row = sheet.createRow(r++);
            put(row, 0, change.getTime().toInstant().atZone(zone).toLocalDateTime(), styles.dateTime);
            put(row, 1, unit.name(), styles.textNext);
            put(row, 2, label, text);
            put(row, 3, convert(amount, 0, flow), number);
            put(row, 4, null, styles.text);
        }
        if (rest >= FuelReportProvider.MIN_ADJUSTED) {
            Row row = sheet.createRow(r++);
            put(row, 0, day, styles.date);
            put(row, 1, unit.name(), styles.textNext);
            put(row, 2, label, text);
            put(row, 3, convert(rest, 0, flow), number);
            put(row, 4, changes.isEmpty() ? "No llegó al límite para avisar; sin hora exacta"
                    : "Lo que siguió después del aviso", styles.textNext);
        }
        return r;
    }

    // Para mostrar el periodo en el encabezado.
    public static String period(Date from, Date to, ZoneId zone) {
        DateTimeFormatter format = DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(zone);
        String first = format.format(from.toInstant());
        String last = format.format(to.toInstant().minusSeconds(1));
        return first.equals(last) ? first : first + " al " + last;
    }

}
