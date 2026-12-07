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
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.traccar.reports.model.FuelReportItem;

import java.io.IOException;
import java.io.OutputStream;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// El Excel del informe de Combustible: tres hojas (Resumen, Día por día, Cargas y pérdidas), encabezado fijo,
// filtros, números como números y la unidad elegida en el título de cada columna. Rojo: quedó bajo el umbral de
// combustible bajo o tuvo pérdidas.
public final class FuelReportExcel {

    public static final double LITERS_PER_GALLON = 3.785411784;

    // Lo que hace falta de cada unidad además de sus días: cómo está ahora.
    public record Unit(long deviceId, String name, String state, double nowLiters, double capacity,
            double lowThreshold) {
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
            case PERCENT -> "% del tanque";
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

    private static String hours(long millis) {
        long minutes = Math.round(millis / 60000.0);
        return String.format("%d:%02d", minutes / 60, minutes % 60);
    }

    private static final class Styles {
        private final CellStyle title;
        private final CellStyle subtitle;
        private final CellStyle header;
        private final CellStyle text;
        private final CellStyle number;
        private final CellStyle textRed;
        private final CellStyle numberRed;
        private final CellStyle total;
        private final CellStyle totalNumber;

        Styles(XSSFWorkbook workbook) {
            Font white = workbook.createFont();
            white.setBold(true);
            white.setFontHeightInPoints((short) 16);
            white.setColor(IndexedColors.WHITE.getIndex());
            title = workbook.createCellStyle();
            title.setFont(white);
            title.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
            title.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            subtitle = workbook.createCellStyle();
            subtitle.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
            subtitle.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            Font bold = workbook.createFont();
            bold.setBold(true);
            header = workbook.createCellStyle();
            header.setFont(bold);
            header.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            header.setBorderBottom(BorderStyle.THIN);
            header.setWrapText(true);

            text = workbook.createCellStyle();
            number = workbook.createCellStyle();
            number.setDataFormat(workbook.createDataFormat().getFormat("#,##0.0"));
            number.setAlignment(HorizontalAlignment.RIGHT);

            Font red = workbook.createFont();
            red.setColor(IndexedColors.DARK_RED.getIndex());
            textRed = workbook.createCellStyle();
            textRed.cloneStyleFrom(text);
            textRed.setFont(red);
            textRed.setFillForegroundColor(IndexedColors.ROSE.getIndex());
            textRed.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            numberRed = workbook.createCellStyle();
            numberRed.cloneStyleFrom(number);
            numberRed.setFont(red);
            numberRed.setFillForegroundColor(IndexedColors.ROSE.getIndex());
            numberRed.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            total = workbook.createCellStyle();
            total.cloneStyleFrom(header);
            totalNumber = workbook.createCellStyle();
            totalNumber.cloneStyleFrom(header);
            totalNumber.setDataFormat(workbook.createDataFormat().getFormat("#,##0.0"));
            totalNumber.setAlignment(HorizontalAlignment.RIGHT);
        }
    }

    private static Sheet sheet(XSSFWorkbook workbook, Styles styles, String name, String heading, String info,
            String[] columns, int[] widths) {
        Sheet sheet = workbook.createSheet(name);
        sheet.getPrintSetup().setLandscape(true);
        sheet.setFitToPage(true);
        sheet.getPrintSetup().setFitWidth((short) 1);
        sheet.getPrintSetup().setFitHeight((short) 0);
        Row titleRow = sheet.createRow(0);
        titleRow.setHeightInPoints(26);
        Cell titleCell = titleRow.createCell(0);
        titleCell.setCellValue(heading);
        titleCell.setCellStyle(styles.title);
        Cell infoCell = sheet.createRow(1).createCell(0);
        infoCell.setCellValue(info);
        infoCell.setCellStyle(styles.subtitle);
        for (int i = 1; i < columns.length; i++) {
            titleRow.createCell(i).setCellStyle(styles.title);
            sheet.getRow(1).createCell(i).setCellStyle(styles.subtitle);
        }
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, columns.length - 1));
        sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, columns.length - 1));
        Row header = sheet.createRow(3);
        header.setHeightInPoints(30);
        for (int i = 0; i < columns.length; i++) {
            Cell cell = header.createCell(i);
            cell.setCellValue(columns[i]);
            cell.setCellStyle(styles.header);
            sheet.setColumnWidth(i, widths[i] * 256);
        }
        sheet.createFreezePane(0, 4);
        return sheet;
    }

    private static void put(Row row, int column, Object value, CellStyle style) {
        Cell cell = row.createCell(column);
        if (value instanceof Number number) {
            cell.setCellValue(number.doubleValue());
        } else if (value != null) {
            cell.setCellValue(value.toString());
        }
        cell.setCellStyle(style);
    }

    public static void write(OutputStream output, String client, String period, String generated, ZoneId zone,
            Measure measure, List<Unit> units, Collection<FuelReportItem> items) throws IOException {

        String unit = unitLabel(measure);
        DateTimeFormatter dayFormat = DateTimeFormatter.ofPattern("EEE d MMM yyyy", new Locale("es")).withZone(zone);
        DateTimeFormatter timeFormat = DateTimeFormatter.ofPattern("HH:mm").withZone(zone);
        DateTimeFormatter dateTimeFormat = DateTimeFormatter.ofPattern("d MMM yyyy HH:mm", new Locale("es"))
                .withZone(zone);
        String info = "Cliente: " + client + " · Periodo: " + period + " · Unidades: " + unit
                + " · Generado: " + generated;

        Map<Long, List<FuelReportItem>> byDevice = new LinkedHashMap<>();
        for (Unit u : units) {
            byDevice.put(u.deviceId(), new ArrayList<>());
        }
        for (FuelReportItem item : items) {
            byDevice.computeIfAbsent(item.getDeviceId(), k -> new ArrayList<>()).add(item);
        }

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Styles styles = new Styles(workbook);

            // Resumen
            Sheet summary = sheet(workbook, styles, "Resumen", "Informe de combustible", info,
                    new String[] {"Unidad", "Estado ahora", "Tiene ahora (" + unit + ")", "Gastó (" + unit + ")",
                        "Cargó (" + unit + ")", "Pérdidas (" + unit + ")", "Horas encendido"},
                    new int[] {28, 16, 16, 14, 14, 15, 16});
            int r = 4;
            double totalNow = 0;
            double totalSpent = 0;
            double totalLoaded = 0;
            double totalLost = 0;
            long totalEngine = 0;
            for (Unit u : units) {
                List<FuelReportItem> days = byDevice.get(u.deviceId());
                double spent = days.stream().mapToDouble(FuelReportItem::getSpent).sum();
                double loaded = days.stream().mapToDouble(FuelReportItem::getLoaded).sum();
                double lost = days.stream().mapToDouble(FuelReportItem::getLost).sum();
                long engine = days.stream().mapToLong(FuelReportItem::getEngineTime).sum();
                boolean ignition = days.stream().anyMatch(FuelReportItem::getIgnitionKnown);
                boolean low = u.capacity() > 0 && u.lowThreshold() > 0
                        && u.nowLiters() / u.capacity() * 100 < u.lowThreshold();
                boolean red = low || lost > 0;
                Row row = summary.createRow(r++);
                put(row, 0, u.name(), red ? styles.textRed : styles.text);
                put(row, 1, low ? u.state() + " · bajo" : u.state(), red ? styles.textRed : styles.text);
                put(row, 2, convert(u.nowLiters(), u.capacity(), measure), red ? styles.numberRed : styles.number);
                put(row, 3, convert(spent, u.capacity(), measure), red ? styles.numberRed : styles.number);
                put(row, 4, convert(loaded, u.capacity(), measure), red ? styles.numberRed : styles.number);
                put(row, 5, convert(lost, u.capacity(), measure), red ? styles.numberRed : styles.number);
                put(row, 6, ignition ? hours(engine) : "Sin dato", red ? styles.textRed : styles.text);
                totalNow += u.nowLiters();
                totalSpent += spent;
                totalLoaded += loaded;
                totalLost += lost;
                totalEngine += engine;
            }
            if (measure != Measure.PERCENT) {
                Row row = summary.createRow(r);
                put(row, 0, "Total", styles.total);
                put(row, 1, units.size() + " unidades", styles.total);
                put(row, 2, convert(totalNow, 0, measure), styles.totalNumber);
                put(row, 3, convert(totalSpent, 0, measure), styles.totalNumber);
                put(row, 4, convert(totalLoaded, 0, measure), styles.totalNumber);
                put(row, 5, convert(totalLost, 0, measure), styles.totalNumber);
                put(row, 6, hours(totalEngine), styles.total);
            }
            summary.setAutoFilter(new CellRangeAddress(3, Math.max(3, r - 1), 0, 6));

            // Día por día
            Sheet daily = sheet(workbook, styles, "Día por día", "Combustible día por día", info,
                    new String[] {"Unidad", "Día", "Inició (" + unit + ")", "Cargó (" + unit + ")",
                        "Pérdida (" + unit + ")", "Gastó (" + unit + ")", "Cerró (" + unit + ")", "Encendió",
                        "Apagó", "Horas encendido"},
                    new int[] {28, 18, 13, 13, 13, 13, 13, 11, 11, 15});
            r = 4;
            for (Unit u : units) {
                for (FuelReportItem day : byDevice.get(u.deviceId())) {
                    double capacity = day.getCapacity() > 0 ? day.getCapacity() : u.capacity();
                    boolean red = day.getLost() > 0;
                    CellStyle t = red ? styles.textRed : styles.text;
                    CellStyle n = red ? styles.numberRed : styles.number;
                    List<FuelReportItem.Segment> segments = day.getSegments();
                    Row row = daily.createRow(r++);
                    put(row, 0, u.name(), t);
                    put(row, 1, dayFormat.format(day.getDay().toInstant()), t);
                    put(row, 2, convert(day.getStartFuel(), capacity, measure), n);
                    put(row, 3, convert(day.getLoaded(), capacity, measure), n);
                    put(row, 4, convert(day.getLost(), capacity, measure), n);
                    put(row, 5, convert(day.getSpent(), capacity, measure), n);
                    put(row, 6, convert(day.getEndFuel(), capacity, measure), n);
                    if (!day.getIgnitionKnown()) {
                        put(row, 7, "Sin dato", t);
                        put(row, 8, "", t);
                        put(row, 9, "", t);
                    } else if (segments.isEmpty()) {
                        put(row, 7, "—", t);
                        put(row, 8, "—", t);
                        put(row, 9, hours(0), t);
                    } else {
                        FuelReportItem.Segment last = segments.get(segments.size() - 1);
                        put(row, 7, timeFormat.format(segments.get(0).getStart().toInstant()), t);
                        put(row, 8, last.getOpen() ? "sigue" : timeFormat.format(last.getEnd().toInstant()), t);
                        put(row, 9, hours(day.getEngineTime()), t);
                    }
                }
            }
            daily.setAutoFilter(new CellRangeAddress(3, Math.max(3, r - 1), 0, 9));

            // Cargas y pérdidas
            Sheet changes = sheet(workbook, styles, "Cargas y pérdidas", "Cargas y pérdidas", info,
                    new String[] {"Fecha y hora", "Unidad", "Qué pasó", "Antes (" + unit + ")",
                        "Después (" + unit + ")", "Cantidad (" + unit + ")"},
                    new int[] {20, 28, 14, 14, 14, 15});
            r = 4;
            for (Unit u : units) {
                for (FuelReportItem day : byDevice.get(u.deviceId())) {
                    double capacity = day.getCapacity() > 0 ? day.getCapacity() : u.capacity();
                    List<Object[]> rows = new ArrayList<>();
                    day.getLoads().forEach(c -> rows.add(new Object[] {c, "Carga"}));
                    day.getDrops().forEach(c -> rows.add(new Object[] {c, "Pérdida"}));
                    rows.sort((a, b) -> ((FuelReportItem.Change) a[0]).getTime()
                            .compareTo(((FuelReportItem.Change) b[0]).getTime()));
                    for (Object[] entry : rows) {
                        FuelReportItem.Change change = (FuelReportItem.Change) entry[0];
                        boolean drop = "Pérdida".equals(entry[1]);
                        CellStyle t = drop ? styles.textRed : styles.text;
                        CellStyle n = drop ? styles.numberRed : styles.number;
                        Row row = changes.createRow(r++);
                        put(row, 0, dateTimeFormat.format(change.getTime().toInstant()), t);
                        put(row, 1, u.name(), t);
                        put(row, 2, entry[1], t);
                        put(row, 3, convert(change.getBefore(), capacity, measure), n);
                        put(row, 4, convert(change.getAfter(), capacity, measure), n);
                        put(row, 5, convert(Math.abs(change.getAfter() - change.getBefore()), capacity, measure), n);
                    }
                }
            }
            if (r == 4) {
                put(changes.createRow(r), 0, "Sin cargas ni pérdidas en el periodo", styles.text);
            } else {
                changes.setAutoFilter(new CellRangeAddress(3, r - 1, 0, 5));
            }

            workbook.write(output);
        }
    }

    // Para mostrar el periodo en el encabezado.
    public static String period(Date from, Date to, ZoneId zone) {
        DateTimeFormatter format = DateTimeFormatter.ofPattern("d MMM yyyy", new Locale("es")).withZone(zone);
        return format.format(from.toInstant()) + " al " + format.format(to.toInstant().minusSeconds(1));
    }

}
