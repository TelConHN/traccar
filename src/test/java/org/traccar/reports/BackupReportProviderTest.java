package org.traccar.reports;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class BackupReportProviderTest {

    private static final ZoneId HN = ZoneId.of("America/Tegucigalpa");

    @Test
    public void testFileName() {
        Set<String> used = new HashSet<>();
        assertEquals("Bus 1 _ HBN-2230", BackupReportProvider.fileName("Bus 1 / HBN-2230", 7, used));
        assertEquals("Camión", BackupReportProvider.fileName("Camión", 8, used));
        assertEquals("Bus escolar 1 (demo)", BackupReportProvider.fileName("Bus escolar 1 (demo)", 13, used));
        assertEquals("camión (9)", BackupReportProvider.fileName("camión", 9, used));
        assertEquals("vehiculo (10)", BackupReportProvider.fileName("", 10, used));
        assertEquals("_etc_passwd", BackupReportProvider.fileName("../etc/passwd", 11, used));
        assertEquals(60, BackupReportProvider.fileName("x".repeat(80), 12, used).length());
    }

    @Test
    public void testDuration() {
        assertEquals("menos de 1 min", BackupReportProvider.duration(0));
        assertEquals("menos de 1 min", BackupReportProvider.duration(10_000));
        assertEquals("45 min", BackupReportProvider.duration(45 * 60_000));
        assertEquals("2 h 05 min", BackupReportProvider.duration((125 * 60_000) + 30_000));
    }

    @Test
    public void testMonthName() {
        assertEquals("Noviembre 2026", BackupReportProvider.monthName(YearMonth.of(2026, 11)));
    }

    @Test
    public void testDaysToBuild() {
        // 23 de diciembre, 10:00 en Honduras: el último día listo es el 22.
        Instant now = LocalDate.of(2026, 12, 23).atTime(10, 0).atZone(HN).toInstant();
        var standard = BackupReportProvider.daysToBuild(now, HN, null);
        assertEquals(LocalDate.of(2026, 12, 22), standard.get(standard.size() - 1));
        // Con 30 días de retención solo se arman 29 hacia atrás: el día 30 ya puede estar a medio borrar.
        assertEquals(29, standard.size());

        var unlimited = BackupReportProvider.daysToBuild(now, HN, -1);
        assertEquals(BackupReportProvider.BACKFILL_DAYS, unlimited.size());

        // A las 2 de la mañana del 23 todavía no se arma el 22: se espera a lo que llega atrasado.
        Instant early = LocalDate.of(2026, 12, 23).atTime(2, 0).atZone(HN).toInstant();
        var waiting = BackupReportProvider.daysToBuild(early, HN, 7);
        assertEquals(LocalDate.of(2026, 12, 21), waiting.get(waiting.size() - 1));
        assertEquals(6, waiting.size());

        assertTrue(BackupReportProvider.daysToBuild(now, HN, 0).isEmpty());
    }

}
