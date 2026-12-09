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

import org.traccar.api.security.PermissionsService;
import org.traccar.handler.FuelSensorHandler;
import org.traccar.helper.model.DeviceUtil;
import org.traccar.helper.model.UserUtil;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.reports.common.ReportUtils;
import org.traccar.reports.model.FuelReportItem;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.io.IOException;
import java.io.OutputStream;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;

// Informe de Combustible: un renglón por unidad y por día, nunca más fino.
//
// No recorre las posiciones: un equipo que reporta cada 10 s deja 260 000 en un mes. Por día lee solo el primer
// y el último reporte (dos consultas por índice, LIMIT 1: es lo mismo que hace el Resumen de Traccar en periodos
// largos) y, para todo el periodo, los eventos de carga, pérdida, encendido y apagado, que son pocos.
//  - Litros al empezar y al terminar el día: el primer y el último reporte del día que traen «fuel».
//  - Cargas y pérdidas: eventos deviceFuelIncrease / deviceFuelDrop (umbrales fijados al calibrar).
//  - Unidades calibradas en el admin: cargado, gastado y perdido salen de los contadores que deja FuelSensorHandler
//    (el del último reporte del día menos el del primero), así que cuentan todo lo real, también lo que no llegó al
//    umbral del aviso, y nada del ruido del sensor. Inicio + cargado - gastado - perdido = final.
//  - Otras: gasto = inicio + cargas - pérdidas - final. Si da negativo, no se sabe por qué subió: queda en 0 y no
//    se inventa una carga.
//  - Encendido: eventos ignitionOn / ignitionOff, que Traccar guarda siempre. El estado al empezar es el del último
//    evento antes del periodo. Si el equipo no tiene ignición (ningún evento y ningún reporte con «ignition»),
//    el día sale con ignitionKnown = false y la app dice «Sin dato de encendido».
public class FuelReportProvider {

    // Hasta cuántos reportes mira desde el borde del día para encontrar uno con «fuel» (bajo la zona muerta del
    // sensor el reporte llega sin litros).
    static final int EDGE_SEARCH = 20;

    interface Positions {
        // El primer (end = false) o el último (end = true) reporte con «fuel» entre from y to, o null.
        Position edge(Date from, Date to, boolean end) throws StorageException;
    }

    private final PermissionsService permissionsService;
    private final ReportUtils reportUtils;
    private final Storage storage;

    @Inject
    public FuelReportProvider(PermissionsService permissionsService, ReportUtils reportUtils, Storage storage) {
        this.permissionsService = permissionsService;
        this.reportUtils = reportUtils;
        this.storage = storage;
    }

    public Collection<FuelReportItem> getObjects(
            long userId, Collection<Long> deviceIds, Collection<Long> groupIds,
            Date from, Date to) throws StorageException {
        reportUtils.checkPeriodLimit(from, to);
        ZoneId zone = UserUtil.getTimezone(
                permissionsService.getServer(), permissionsService.getUser(userId)).toZoneId();
        List<FuelReportItem> result = new ArrayList<>();
        for (Device device : DeviceUtil.getAccessibleDevices(storage, userId, deviceIds, groupIds)) {
            List<Event> events = getEvents(device.getId(), from, to);
            Event before = getIgnitionBefore(device.getId(), from);
            Boolean initialOn = before != null ? Event.TYPE_IGNITION_ON.equals(before.getType()) : null;
            result.addAll(calculate(device, from, to, zone, events, initialOn,
                    (start, end, last) -> findEdge(device.getId(), start, end, last)));
        }
        return result;
    }

    public void getExcel(
            OutputStream output, long userId, Collection<Long> deviceIds, Collection<Long> groupIds,
            Date from, Date to, String unit) throws StorageException, IOException {
        Collection<FuelReportItem> items = getObjects(userId, deviceIds, groupIds, from, to);
        ZoneId zone = UserUtil.getTimezone(
                permissionsService.getServer(), permissionsService.getUser(userId)).toZoneId();
        List<FuelReportExcel.Unit> units = new ArrayList<>();
        for (Device device : DeviceUtil.getAccessibleDevices(storage, userId, deviceIds, groupIds)) {
            Position latest = device.getPositionId() > 0 ? storage.getObject(Position.class, new Request(
                    new Columns.All(), new Condition.Equals("id", device.getPositionId()))) : null;
            boolean hasDays = items.stream().anyMatch(item -> item.getDeviceId() == device.getId());
            if (!hasDays && (latest == null || !latest.hasAttribute(Position.KEY_FUEL))) {
                continue;
            }
            double now = latest != null ? latest.getDouble(Position.KEY_FUEL) : 0;
            double level = latest != null ? latest.getDouble(Position.KEY_FUEL_LEVEL) : 0;
            String state;
            if (!Device.STATUS_ONLINE.equals(device.getStatus())) {
                state = "Sin reportar";
            } else if (latest != null && latest.hasAttribute(Position.KEY_IGNITION)) {
                state = latest.getBoolean(Position.KEY_IGNITION) ? "Encendido" : "Apagado";
            } else {
                state = "Reportando";
            }
            units.add(new FuelReportExcel.Unit(device.getId(), device.getName(), state, now,
                    level > 0 ? Math.round(now / level * 1000) / 10.0 : 0,
                    device.getDouble("fuelLowThreshold")));
        }
        String generated = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", new Locale("es"))
                .withZone(zone).format(new Date().toInstant());
        FuelReportExcel.write(output, permissionsService.getUser(userId).getName(),
                FuelReportExcel.period(from, to, zone), generated, zone,
                FuelReportExcel.measure(unit), units, items);
    }

    private List<Event> getEvents(long deviceId, Date from, Date to) throws StorageException {
        return storage.getObjects(Event.class, new Request(
                new Columns.All(),
                Condition.merge(List.of(
                        new Condition.Equals("deviceId", deviceId),
                        new Condition.Between("eventTime", from, to),
                        new Condition.Or(
                                new Condition.Or(
                                        new Condition.Equals("type", Event.TYPE_DEVICE_FUEL_INCREASE),
                                        new Condition.Equals("type", Event.TYPE_DEVICE_FUEL_DROP)),
                                new Condition.Or(
                                        new Condition.Equals("type", Event.TYPE_IGNITION_ON),
                                        new Condition.Equals("type", Event.TYPE_IGNITION_OFF))))),
                new Order("eventTime")));
    }

    private Event getIgnitionBefore(long deviceId, Date from) throws StorageException {
        return storage.getObject(Event.class, new Request(
                new Columns.All(),
                Condition.merge(List.of(
                        new Condition.Equals("deviceId", deviceId),
                        new Condition.Compare("eventTime", "<", from),
                        new Condition.Or(
                                new Condition.Equals("type", Event.TYPE_IGNITION_ON),
                                new Condition.Equals("type", Event.TYPE_IGNITION_OFF)))),
                new Order("eventTime", true, 1)));
    }

    private Position findEdge(long deviceId, Date from, Date to, boolean end) throws StorageException {
        List<Position> positions = storage.getObjects(Position.class, new Request(
                new Columns.All(),
                new Condition.And(
                        new Condition.Equals("deviceId", deviceId),
                        new Condition.Between("fixTime", from, to)),
                new Order("fixTime", end, EDGE_SEARCH)));
        for (Position position : positions) {
            if (position.hasAttribute(Position.KEY_FUEL)) {
                return position;
            }
        }
        return null;
    }

    static List<FuelReportItem> calculate(
            Device device, Date from, Date to, ZoneId zone, List<Event> events, Boolean initialOn,
            Positions positions) throws StorageException {

        List<FuelReportItem> items = new ArrayList<>();
        // Encendido al empezar: el último evento antes del periodo. Sin eventos, no se sabe (null).
        Boolean on = initialOn;
        Date onSince = Boolean.TRUE.equals(on) ? from : null;
        int eventIndex = 0;

        ZonedDateTime dayStart = from.toInstant().atZone(zone).truncatedTo(ChronoUnit.DAYS);
        while (dayStart.toInstant().isBefore(to.toInstant())) {
            ZonedDateTime nextDay = dayStart.plusDays(1);
            Date start = Date.from(dayStart.toInstant()).before(from) ? from : Date.from(dayStart.toInstant());
            Date end = Date.from(nextDay.toInstant()).after(to) ? to : Date.from(nextDay.toInstant());

            FuelReportItem item = new FuelReportItem();
            item.setDeviceId(device.getId());
            item.setDeviceName(device.getName());
            item.setDay(Date.from(dayStart.toInstant()));

            // Eventos del día, en orden.
            boolean ignitionSeen = on != null;
            if (Boolean.TRUE.equals(on)) {
                onSince = start;
            }
            while (eventIndex < events.size() && events.get(eventIndex).getEventTime().before(end)) {
                Event event = events.get(eventIndex++);
                Date time = event.getEventTime();
                switch (event.getType()) {
                    case Event.TYPE_DEVICE_FUEL_INCREASE -> item.getLoads().add(new FuelReportItem.Change(
                            time, event.getDouble("before"), event.getDouble("after")));
                    case Event.TYPE_DEVICE_FUEL_DROP -> item.getDrops().add(new FuelReportItem.Change(
                            time, event.getDouble("before"), event.getDouble("after")));
                    case Event.TYPE_IGNITION_ON -> {
                        ignitionSeen = true;
                        if (!Boolean.TRUE.equals(on)) {
                            on = true;
                            onSince = time;
                        }
                    }
                    case Event.TYPE_IGNITION_OFF -> {
                        ignitionSeen = true;
                        if (Boolean.TRUE.equals(on)) {
                            item.getSegments().add(new FuelReportItem.Segment(onSince, time, false));
                        }
                        on = false;
                        onSince = null;
                    }
                    default -> {
                    }
                }
            }

            Position first = positions.edge(start, end, false);
            Position last = first != null ? positions.edge(start, end, true) : null;

            if (Boolean.TRUE.equals(on)) {
                boolean lastDay = !end.before(to);
                Date segmentEnd = lastDay && last != null ? last.getFixTime() : end;
                if (segmentEnd.after(onSince)) {
                    item.getSegments().add(new FuelReportItem.Segment(onSince, segmentEnd, lastDay));
                }
            }

            if (first != null && last != null) {
                item.setStartTime(first.getFixTime());
                item.setEndTime(last.getFixTime());
                item.setStartFuel(first.getDouble(Position.KEY_FUEL));
                item.setEndFuel(last.getDouble(Position.KEY_FUEL));
                double level = last.getDouble(Position.KEY_FUEL_LEVEL);
                if (level > 0) {
                    item.setCapacity(Math.round(last.getDouble(Position.KEY_FUEL) / level * 1000) / 10.0);
                }
                double loaded;
                double lost;
                double spent;
                if (first.hasAttribute(FuelSensorHandler.KEY_LOADED)
                        && last.hasAttribute(FuelSensorHandler.KEY_LOADED)) {
                    // Calibradas en el admin: contadores como un odómetro (FuelSensorHandler), con todo lo que de
                    // verdad cargó, gastó o perdió, aunque no haya llegado al umbral del aviso.
                    loaded = counted(first, last, FuelSensorHandler.KEY_LOADED);
                    spent = counted(first, last, FuelSensorHandler.KEY_SPENT);
                    lost = counted(first, last, FuelSensorHandler.KEY_LOST);
                } else {
                    loaded = item.getLoads().stream().mapToDouble(c -> c.getAfter() - c.getBefore()).sum();
                    lost = item.getDrops().stream().mapToDouble(c -> c.getBefore() - c.getAfter()).sum();
                    // Si da negativo no se sabe por qué subió: no se inventa una carga.
                    spent = Math.max(0, item.getStartFuel() + loaded - lost - item.getEndFuel());
                }
                item.setLoaded(round(loaded));
                item.setLost(round(lost));
                item.setSpent(round(spent));
                item.setIgnitionKnown(ignitionSeen || first.hasAttribute(Position.KEY_IGNITION));
                item.setEngineTime(item.getSegments().stream()
                        .mapToLong(s -> s.getEnd().getTime() - s.getStart().getTime()).sum());
                items.add(item);
            }

            dayStart = nextDay;
        }
        return items;
    }

    private static double counted(Position first, Position last, String key) {
        return Math.max(0, last.getDouble(key) - first.getDouble(key));
    }

    private static double round(double liters) {
        return Math.round(liters * 10) / 10.0;
    }

}
