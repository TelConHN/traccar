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

import org.traccar.api.security.ClientRestrictions;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.model.DeviceUtil;
import org.traccar.helper.model.PositionUtil;
import org.traccar.helper.model.UserUtil;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Geofence;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.model.User;
import org.traccar.reports.common.ReportUtils;
import org.traccar.reports.model.StopReportItem;
import org.traccar.reports.model.SummaryReportItem;
import org.traccar.reports.model.TripReportItem;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * «Mi respaldo» (servicio «Reportes y respaldo»): todo lo de un mes de la cuenta en un ZIP.
 *
 * <p><b>Se arma de a un día y se guarda; la descarga no consulta la base.</b> Armarlo al pedirlo obligaba a recorrer
 * cada punto del mes de cada vehículo en cada descarga, y con muchos clientes a la vez eso competía con el rastreo en
 * vivo. Además no alcanzaba: con la retención estándar de 30 días (scripts/trim-positions.sh), cuando un mes de 31
 * días termina, su día 1 ya se borró. Así, {@code TaskBackups} guarda cada día una sola vez, de madrugada, mientras
 * sus datos todavía existen, y descargar es copiar archivos ya listos.
 *
 * <p>En disco: {@code data/respaldos/<cuenta>/<AAAA-MM>/<DD>/} con un CSV comprimido por informe y uno por vehículo
 * con su recorrido. Un día se escribe en una carpeta temporal y se renombra al terminar: o está completo o no está.
 * Se guardan {@value #MONTHS_KEPT} meses.
 */
public class BackupReportProvider {

    public static final int MONTHS_KEPT = 12;
    /** Días hacia atrás que se arman al activar el servicio, si la retención de la cuenta los conserva. */
    public static final int BACKFILL_DAYS = 62;

    private static final Path ROOT = Paths.get("data", "respaldos");
    private static final Locale ES = Locale.forLanguageTag("es-HN");
    private static final DateTimeFormatter FECHA_HORA = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");
    private static final DateTimeFormatter FECHA = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final double NUDOS_A_KMH = 1.852;
    private static final String NL = "\r\n";

    private static final String VEHICULOS = "vehiculos.tsv";
    private static final String POSICIONES = "p-";

    /** Archivo del ZIP, archivo de cada día y su encabezado, en el orden en que van en el ZIP. */
    private static final Map<String, String[]> INFORMES = new LinkedHashMap<>();

    static {
        INFORMES.put("resumen-por-dia.csv", new String[] {"resumen.csv.gz",
                "Fecha,Vehículo,Distancia (km),Velocidad máxima (km/h),Velocidad promedio (km/h),"
                        + "Horas de motor,Odómetro al empezar (km),Odómetro al terminar (km)"});
        INFORMES.put("viajes.csv", new String[] {"viajes.csv.gz",
                "Vehículo,Salida,Llegada,Duración,Distancia (km),Velocidad promedio (km/h),"
                        + "Velocidad máxima (km/h),Desde,Hasta,Conductor"});
        INFORMES.put("paradas.csv", new String[] {"paradas.csv.gz",
                "Vehículo,Desde,Hasta,Duración,Dirección,Latitud,Longitud"});
        INFORMES.put("eventos.csv", new String[] {"eventos.csv.gz",
                "Fecha y hora,Vehículo,Evento,Detalle,Geocerca"});
    }

    private static final String ENCABEZADO_RECORRIDO = "Fecha y hora,Latitud,Longitud,Velocidad (km/h),"
            + "Rumbo (grados),Altitud (m),Dirección,Encendido,Voltaje (V),Distancia acumulada (km),"
            + "Tarjeta del conductor,Válida";

    // Los mismos nombres que muestra la app (traccar-web, l10n/es.json), salvo el encendido, que allá dice
    // «Llave encendido ON». Un tipo que no esté aquí sale con su nombre técnico: mejor eso que perderlo.
    private static final Map<String, String> EVENTOS = Map.ofEntries(
            Map.entry(Event.TYPE_DEVICE_ONLINE, "Dispositivo en línea"),
            Map.entry(Event.TYPE_DEVICE_OFFLINE, "Dispositivo fuera de línea"),
            Map.entry(Event.TYPE_DEVICE_UNKNOWN, "Estado del dispositivo desconocido"),
            Map.entry(Event.TYPE_DEVICE_INACTIVE, "Dispositivo inactivo"),
            Map.entry(Event.TYPE_DEVICE_MOVING, "En movimiento"),
            Map.entry(Event.TYPE_DEVICE_STOPPED, "Detenido"),
            Map.entry(Event.TYPE_DEVICE_OVERSPEED, "Límite de velocidad excedido"),
            Map.entry(Event.TYPE_DEVICE_FUEL_DROP, "Pérdida de combustible"),
            Map.entry(Event.TYPE_DEVICE_FUEL_INCREASE, "Incremento de combustible"),
            Map.entry(Event.TYPE_GEOFENCE_ENTER, "Entrada en la geocerca"),
            Map.entry(Event.TYPE_GEOFENCE_EXIT, "Salida de la geocerca"),
            Map.entry(Event.TYPE_ALARM, "Alarma"),
            Map.entry(Event.TYPE_IGNITION_ON, "Encendido"),
            Map.entry(Event.TYPE_IGNITION_OFF, "Apagado"),
            Map.entry(Event.TYPE_MAINTENANCE, "Se requiere mantenimiento"),
            Map.entry(Event.TYPE_DRIVER_CHANGED, "Cambio de conductor"),
            Map.entry(Event.TYPE_COMMAND_RESULT, "Resultado del comando"),
            Map.entry(Event.TYPE_QUEUED_COMMAND_SENT, "Comando en cola enviado"));

    private static final Map<String, String> ALARMAS = Map.ofEntries(
            Map.entry(Position.ALARM_SOS, "SOS"),
            Map.entry(Position.ALARM_POWER_CUT, "Alimentación desconectada"),
            Map.entry(Position.ALARM_LOW_BATTERY, "Batería baja"),
            Map.entry(Position.ALARM_LOW_POWER, "Voltaje de alimentación bajo"),
            Map.entry(Position.ALARM_VIBRATION, "Vibración"),
            Map.entry(Position.ALARM_TAMPERING, "Manipulación"),
            Map.entry(Position.ALARM_OVERSPEED, "Exceso de velocidad"),
            Map.entry(Position.ALARM_POWER_OFF, "Apagado"),
            Map.entry(Position.ALARM_POWER_ON, "Encendido"),
            Map.entry(Position.ALARM_DOOR, "Puerta"),
            Map.entry(Position.ALARM_MOVEMENT, "Movimiento"),
            Map.entry(Position.ALARM_ACCIDENT, "Accidente"),
            Map.entry(Position.ALARM_JAMMING, "Interferencia"),
            Map.entry(Position.ALARM_REMOVING, "Desmontaje"),
            Map.entry(Position.ALARM_FATIGUE_DRIVING, "Fatiga del conductor"),
            Map.entry(Position.ALARM_IDLE, "Ralentí"),
            Map.entry("lowFuel", "Combustible bajo"),
            Map.entry(Position.ALARM_FUEL_LEAK, "Fuga de combustible"),
            Map.entry(Position.ALARM_TOW, "Remolque"));

    private final Config config;
    private final Storage storage;
    private final ReportUtils reportUtils;
    private final SummaryReportProvider summaryReportProvider;
    private final EventsReportProvider eventsReportProvider;

    @Inject
    public BackupReportProvider(
            Config config, Storage storage, ReportUtils reportUtils,
            SummaryReportProvider summaryReportProvider, EventsReportProvider eventsReportProvider) {
        this.config = config;
        this.storage = storage;
        this.reportUtils = reportUtils;
        this.summaryReportProvider = summaryReportProvider;
        this.eventsReportProvider = eventsReportProvider;
    }

    /** Un mes guardado: cuántos días tiene y cuáles (del primero al último). */
    public record Month(String month, int days, int firstDay, int lastDay) {
    }

    // ── Reglas puras (probadas en BackupReportProviderTest) ─────────────────────────────────────────────────

    /** «Noviembre 2026». */
    public static String monthName(YearMonth month) {
        String name = month.getMonth().getDisplayName(TextStyle.FULL, ES);
        return name.substring(0, 1).toUpperCase(ES) + name.substring(1) + " " + month.getYear();
    }

    /**
     * Nombre de archivo para un vehículo: sin barras ni signos que Windows no acepta, y distinto de los demás
     * aunque dos vehículos se llamen igual.
     */
    public static String fileName(String name, long id, Set<String> used) {
        String clean = name == null ? "" : name.replaceAll("[^\\p{L}\\p{N} ._()-]", "_").trim();
        clean = clean.replaceAll("^[.]+", "");
        if (clean.length() > 60) {
            clean = clean.substring(0, 60).trim();
        }
        if (clean.isEmpty() || !used.add(clean.toLowerCase(ES))) {
            clean = (clean.isEmpty() ? "vehiculo" : clean) + " (" + id + ")";
            used.add(clean.toLowerCase(ES));
        }
        return clean;
    }

    /** «2 h 05 min» a partir de milisegundos. */
    public static String duration(long millis) {
        long minutes = Math.max(0, millis) / 60_000;
        if (minutes == 0) {
            return "menos de 1 min";
        }
        return minutes >= 60
                ? String.format(Locale.ROOT, "%d h %02d min", minutes / 60, minutes % 60)
                : minutes + " min";
    }

    /**
     * Qué días hay que armar para una cuenta: hasta ayer (un día se arma pasadas las 3 de la mañana, para dar tiempo a
     * los equipos que mandan atrasado lo que guardaron sin señal) y, hacia atrás, solo los que la retención todavía
     * conserva. {@code retentionDays} es el de la cuenta: -1 nunca se borra, sin valor son 30.
     */
    public static List<LocalDate> daysToBuild(Instant now, ZoneId zone, Integer retentionDays) {
        LocalDate last = now.atZone(zone).minusHours(3).toLocalDate().minusDays(1);
        int retention = retentionDays == null ? 30 : retentionDays;
        int back = retention < 0 ? BACKFILL_DAYS : Math.min(BACKFILL_DAYS, Math.max(retention - 1, 0));
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate day = last.minusDays(back - 1L); !day.isAfter(last); day = day.plusDays(1)) {
            days.add(day);
        }
        return days;
    }

    private static String cell(Object value) {
        return CsvExportProvider.formatCell(value);
    }

    private static String number(String format, double value) {
        return String.format(Locale.ROOT, format, value);
    }

    // Los informes de Excel y los Writer cierran el flujo al terminar: dentro de un ZIP eso lo cerraría entero.
    private static OutputStream keepOpen(OutputStream target) {
        return new FilterOutputStream(target) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                flush();
            }
        };
    }

    private static Writer gzipWriter(Path file) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(file)), StandardCharsets.UTF_8));
    }

    private static Path monthDir(long userId, YearMonth month) {
        return ROOT.resolve(String.valueOf(userId)).resolve(month.toString());
    }

    private static void deleteTree(Path path) throws IOException {
        if (Files.exists(path)) {
            try (Stream<Path> walk = Files.walk(path)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            }
        }
    }

    private static List<Path> dayDirs(Path month) throws IOException {
        if (!Files.isDirectory(month)) {
            return List.of();
        }
        try (Stream<Path> list = Files.list(month)) {
            return list.filter(p -> p.getFileName().toString().matches("\\d{2}") && Files.isDirectory(p))
                    .sorted().toList();
        }
    }

    // ── Armar un día (lo llama TaskBackups) ─────────────────────────────────────────────────────────────────

    public ZoneId zoneOf(User user) throws StorageException {
        Server server = storage.getObject(Server.class, new Request(new Columns.All()));
        return UserUtil.getTimezone(server, user).toZoneId();
    }

    public boolean isBuilt(long userId, LocalDate day) {
        return Files.isDirectory(monthDir(userId, YearMonth.from(day))
                .resolve(String.format(Locale.ROOT, "%02d", day.getDayOfMonth())));
    }

    /** Guarda un día de la cuenta. No hace nada si ya está. */
    public void buildDay(User user, LocalDate day, ZoneId zone) throws StorageException, IOException {
        if (isBuilt(user.getId(), day)) {
            return;
        }
        Path month = monthDir(user.getId(), YearMonth.from(day));
        String dd = String.format(Locale.ROOT, "%02d", day.getDayOfMonth());
        Path tmp = month.resolve(".tmp-" + dd);
        deleteTree(tmp);
        Files.createDirectories(tmp);

        Date from = Date.from(day.atStartOfDay(zone).toInstant());
        Date to = Date.from(day.plusDays(1).atStartOfDay(zone).toInstant().minusMillis(1));
        long userId = user.getId();
        List<Long> none = List.of();
        List<Device> devices = new ArrayList<>(DeviceUtil.getAccessibleDevices(storage, userId, none, none));
        devices.sort(Comparator.comparing(device -> String.valueOf(device.getName()).toLowerCase(ES)));
        Map<Long, String> names = devices.stream()
                .collect(Collectors.toMap(Device::getId, d -> String.valueOf(d.getName()), (a, b) -> a));
        DateTimeFormatter dateTime = FECHA_HORA.withZone(zone);
        String fecha = FECHA.format(day);

        try (Writer writer = Files.newBufferedWriter(tmp.resolve(VEHICULOS), StandardCharsets.UTF_8)) {
            for (Device device : devices) {
                writer.write(device.getId() + "\t" + names.get(device.getId()).replaceAll("[\\t\\r\\n]", " ") + "\n");
            }
        }

        for (Device device : devices) {
            if (ClientRestrictions.deniedFor(user, device, ClientRestrictions.KEY_NO_HISTORY)) {
                continue;
            }
            Path file = tmp.resolve(POSICIONES + device.getId() + ".csv.gz");
            boolean any = false;
            int limit = config.getInteger(Keys.REPORT_MAX_POSITIONS);
            try (Writer writer = gzipWriter(file);
                    var positions = PositionUtil.getPositionsStream(storage, device.getId(), from, to, limit)) {
                var iterator = positions.iterator();
                while (iterator.hasNext()) {
                    writer.write(positionRow(iterator.next(), dateTime));
                    any = true;
                }
            }
            if (!any) {
                Files.delete(file);
            }
        }

        try (Writer writer = gzipWriter(tmp.resolve("resumen.csv.gz"))) {
            for (SummaryReportItem item : summaryReportProvider.getObjects(userId, none, none, from, to, false)) {
                writer.write(String.join(",", fecha, cell(item.getDeviceName()),
                        number("%.2f", item.getDistance() / 1000),
                        number("%.0f", item.getMaxSpeed() * NUDOS_A_KMH),
                        // Traccar la deja en 0 cuando no es creíble (ReportUtils.isPlausibleAverageSpeed): mejor vacía.
                        item.getAverageSpeed() > 0 ? number("%.0f", item.getAverageSpeed() * NUDOS_A_KMH) : "",
                        item.getEngineHours() > 0 ? duration(item.getEngineHours()) : "",
                        number("%.1f", item.getStartOdometer() / 1000),
                        number("%.1f", item.getEndOdometer() / 1000)) + NL);
            }
        }

        try (Writer trips = gzipWriter(tmp.resolve("viajes.csv.gz"));
                Writer stops = gzipWriter(tmp.resolve("paradas.csv.gz"))) {
            for (Device device : devices) {
                String name = cell(names.get(device.getId()));
                for (TripReportItem trip : reportUtils.detectTripsAndStops(device, from, to, TripReportItem.class)) {
                    trips.write(String.join(",", name,
                            dateTime.format(trip.getStartTime().toInstant()),
                            dateTime.format(trip.getEndTime().toInstant()),
                            duration(trip.getDuration()),
                            number("%.2f", trip.getDistance() / 1000),
                            number("%.0f", trip.getAverageSpeed() * NUDOS_A_KMH),
                            number("%.0f", trip.getMaxSpeed() * NUDOS_A_KMH),
                            cell(trip.getStartAddress()), cell(trip.getEndAddress()),
                            cell(trip.getDriverName())) + NL);
                }
                for (StopReportItem stop : reportUtils.detectTripsAndStops(device, from, to, StopReportItem.class)) {
                    stops.write(String.join(",", name,
                            dateTime.format(stop.getStartTime().toInstant()),
                            dateTime.format(stop.getEndTime().toInstant()),
                            duration(stop.getDuration()),
                            cell(stop.getAddress()),
                            number("%.6f", stop.getLatitude()),
                            number("%.6f", stop.getLongitude())) + NL);
                }
            }
        }

        Map<Long, String> geofences = storage.getObjects(Geofence.class, new Request(
                new Columns.All(), new Condition.Permission(User.class, userId, Geofence.class))).stream()
                .collect(Collectors.toMap(Geofence::getId, g -> String.valueOf(g.getName()), (a, b) -> a));
        List<String> all = List.of();
        try (Writer writer = gzipWriter(tmp.resolve("eventos.csv.gz"));
                Stream<Event> events = eventsReportProvider.getObjects(userId, none, none, all, all, from, to)) {
            var iterator = events.iterator();
            while (iterator.hasNext()) {
                Event event = iterator.next();
                String alarm = event.getString(Position.KEY_ALARM);
                writer.write(String.join(",",
                        dateTime.format(event.getEventTime().toInstant()),
                        cell(names.getOrDefault(event.getDeviceId(), String.valueOf(event.getDeviceId()))),
                        cell(EVENTOS.getOrDefault(event.getType(), event.getType())),
                        cell(alarm == null ? "" : ALARMAS.getOrDefault(alarm, alarm)),
                        cell(event.getGeofenceId() > 0 ? geofences.getOrDefault(event.getGeofenceId(), "") : ""))
                        + NL);
            }
        }

        Files.move(tmp, month.resolve(dd), StandardCopyOption.ATOMIC_MOVE);
    }

    private static String positionRow(Position position, DateTimeFormatter format) {
        return String.join(",",
                format.format(position.getFixTime().toInstant()),
                number("%.6f", position.getLatitude()),
                number("%.6f", position.getLongitude()),
                number("%.1f", position.getSpeed() * NUDOS_A_KMH),
                number("%.0f", position.getCourse()),
                number("%.0f", position.getAltitude()),
                cell(position.getAddress()),
                position.hasAttribute(Position.KEY_IGNITION)
                        ? (position.getBoolean(Position.KEY_IGNITION) ? "Sí" : "No") : "",
                position.hasAttribute(Position.KEY_POWER)
                        ? number("%.2f", position.getDouble(Position.KEY_POWER)) : "",
                position.hasAttribute(Position.KEY_TOTAL_DISTANCE)
                        ? number("%.2f", position.getDouble(Position.KEY_TOTAL_DISTANCE) / 1000) : "",
                cell(position.getString(Position.KEY_DRIVER_UNIQUE_ID)),
                position.getValid() ? "Sí" : "No") + NL;
    }

    /** Borra los meses que pasaron de {@value #MONTHS_KEPT} y todo lo de las cuentas que ya no existen. */
    public void cleanup(Instant now, Set<Long> existingUsers) throws IOException {
        if (!Files.isDirectory(ROOT)) {
            return;
        }
        YearMonth oldest = YearMonth.from(now.atZone(ZoneId.of("UTC"))).minusMonths(MONTHS_KEPT);
        try (DirectoryStream<Path> users = Files.newDirectoryStream(ROOT)) {
            for (Path user : users) {
                if (!Files.isDirectory(user)) {
                    continue;
                }
                String id = user.getFileName().toString();
                // Lista vacía = algo falló al leerla: nunca se borra una cuenta por eso.
                if (!existingUsers.isEmpty() && id.matches("\\d+") && !existingUsers.contains(Long.valueOf(id))) {
                    deleteTree(user);
                    continue;
                }
                try (Stream<Path> months = Files.list(user)) {
                    for (Path month : months.toList()) {
                        String name = month.getFileName().toString();
                        if (name.matches("\\d{4}-\\d{2}") && YearMonth.parse(name).isBefore(oldest)) {
                            deleteTree(month);
                        }
                    }
                }
            }
        }
    }

    // ── Descargar ───────────────────────────────────────────────────────────────────────────────────────────

    /** Los meses guardados de la cuenta, del más nuevo al más viejo. */
    public List<Month> months(long userId) throws IOException {
        Path user = ROOT.resolve(String.valueOf(userId));
        if (!Files.isDirectory(user)) {
            return List.of();
        }
        List<Month> result = new ArrayList<>();
        try (Stream<Path> months = Files.list(user)) {
            for (Path month : months.sorted(Comparator.reverseOrder()).toList()) {
                String name = month.getFileName().toString();
                if (!name.matches("\\d{4}-\\d{2}")) {
                    continue;
                }
                List<Path> days = dayDirs(month);
                if (!days.isEmpty()) {
                    result.add(new Month(name, days.size(),
                            Integer.parseInt(days.get(0).getFileName().toString()),
                            Integer.parseInt(days.get(days.size() - 1).getFileName().toString())));
                }
            }
        }
        return result;
    }

    public boolean hasMonth(long userId, YearMonth month) throws IOException {
        return !dayDirs(monthDir(userId, month)).isEmpty();
    }

    /** Junta los días guardados del mes en un ZIP. Solo lee archivos: no toca la base. */
    public void writeZip(OutputStream output, User user, YearMonth month) throws IOException {
        List<Path> days = dayDirs(monthDir(user.getId(), month));

        // El nombre más reciente de cada vehículo, y qué vehículos tienen recorrido guardado.
        Map<Long, String> names = new TreeMap<>();
        Set<Long> withPositions = new TreeSet<>();
        for (Path day : days) {
            Path list = day.resolve(VEHICULOS);
            if (Files.exists(list)) {
                try (BufferedReader reader = Files.newBufferedReader(list, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        int tab = line.indexOf('\t');
                        if (tab > 0) {
                            names.put(Long.parseLong(line.substring(0, tab)), line.substring(tab + 1));
                        }
                    }
                }
            }
            try (DirectoryStream<Path> files = Files.newDirectoryStream(day, POSICIONES + "*.csv.gz")) {
                for (Path file : files) {
                    String n = file.getFileName().toString();
                    withPositions.add(Long.parseLong(n.substring(POSICIONES.length(), n.indexOf('.'))));
                }
            }
        }

        try (ZipOutputStream zip = new ZipOutputStream(output, StandardCharsets.UTF_8)) {
            zip.putNextEntry(new ZipEntry("LEEME.txt"));
            write(zip, readme(user, month, days, names));
            zip.closeEntry();

            for (var entry : INFORMES.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                write(zip, entry.getValue()[1] + NL);
                for (Path day : days) {
                    copyGzip(day.resolve(entry.getValue()[0]), zip);
                }
                zip.closeEntry();
            }

            Set<String> used = new HashSet<>();
            List<Long> ordered = new ArrayList<>(withPositions);
            ordered.sort(Comparator.comparing(id -> names.getOrDefault(id, "").toLowerCase(ES)));
            for (long deviceId : ordered) {
                String name = fileName(names.get(deviceId), deviceId, used);
                zip.putNextEntry(new ZipEntry("recorridos/" + name + ".csv"));
                write(zip, ENCABEZADO_RECORRIDO + NL);
                for (Path day : days) {
                    copyGzip(day.resolve(POSICIONES + deviceId + ".csv.gz"), zip);
                }
                zip.closeEntry();
            }
        }
    }

    private static void write(OutputStream stream, String text) throws IOException {
        Writer writer = new OutputStreamWriter(keepOpen(stream), StandardCharsets.UTF_8);
        writer.write('\uFEFF');
        writer.write(text);
        writer.flush();
    }

    private static void copyGzip(Path file, OutputStream target) throws IOException {
        if (Files.exists(file)) {
            try (InputStream input = new GZIPInputStream(Files.newInputStream(file))) {
                input.transferTo(target);
            }
        }
    }

    private static String readme(User user, YearMonth month, List<Path> days, Map<Long, String> names) {
        StringBuilder text = new StringBuilder();
        text.append("Respaldo de ").append(user.getName()).append(" - ").append(monthName(month)).append(NL);
        if (!days.isEmpty()) {
            text.append("Trae del ").append(Integer.parseInt(days.get(0).getFileName().toString()))
                    .append(" al ").append(Integer.parseInt(days.get(days.size() - 1).getFileName().toString()))
                    .append(" de ").append(month.getMonth().getDisplayName(TextStyle.FULL, ES))
                    .append(" (").append(days.size()).append(days.size() == 1 ? " día)." : " días).").append(NL);
        }
        text.append(NL).append("Qué trae este archivo (todo se abre con Excel):").append(NL);
        text.append("- resumen-por-dia.csv: cada vehículo, día por día: distancia, velocidades y horas de motor.")
                .append(NL);
        text.append("- viajes.csv: cada viaje, con salida, llegada, duración y distancia.").append(NL);
        text.append("- paradas.csv: dónde se detuvo cada vehículo y cuánto tiempo.").append(NL);
        text.append("- eventos.csv: alertas y avisos.").append(NL);
        text.append("- recorridos: un archivo por vehículo con cada punto que mandó el GPS.").append(NL).append(NL);
        text.append("Vehículos (").append(names.size()).append("):").append(NL);
        for (String name : names.values().stream().sorted(String.CASE_INSENSITIVE_ORDER).toList()) {
            text.append("- ").append(name).append(NL);
        }
        text.append(NL).append("Guárdelo en su computadora o en su correo: es su copia y no vence.").append(NL);
        return text.toString();
    }

}
