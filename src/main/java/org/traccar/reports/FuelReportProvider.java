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
import org.traccar.handler.FuelRate;
import org.traccar.handler.FuelSensorHandler;
import org.traccar.handler.events.FuelLowEventHandler;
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
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;

// Informe de Combustible: un renglón por unidad y por día, nunca más fino.
//
// No recorre las posiciones: un equipo que reporta cada 10 s deja 260 000 en un mes. Por día lee solo el primer
// y el último reporte (dos consultas por índice, LIMIT 1: es lo mismo que hace el Resumen de Traccar en periodos
// largos) y, para todo el periodo, los eventos de carga, pérdida, encendido y apagado, que son pocos.
//  - Litros al empezar y al terminar el día: el primer y el último reporte del día que traen «fuel».
//  - Cargas y pérdidas: eventos deviceFuelIncrease / deviceFuelDrop (umbrales fijados al calibrar).
//  - Unidades calibradas en el admin: cargado, gastado y perdido salen de los contadores que deja FuelSensorHandler
//    (el del último reporte del día menos el del primero), así que cuentan todo lo real, también lo que no llegó al
//    umbral del aviso, y nada del ruido del sensor.
//  - Otras: gasto = inicio + cargas - pérdidas - final. Si da negativo, no se sabe por qué subió: queda en 0 y no
//    se inventa una carga.
//  - Cada día empieza con lo que cerró el día con datos anterior, así lo que pasó entre los dos no se pierde.
//  - Ajuste: lo que cambió la lectura sin ser carga, gasto ni pérdida (al arrancar el filtro de nuevo o recalibrar).
//    Se muestra aparte: inicio + cargado - gastado - perdido + ajuste = final, siempre.
//  - Si ese ajuste es de un escalón y viene pocos días después de un consumo o una carga, no es un ajuste: es lo que
//    faltó medir ese día (el sensor tarda hasta 3 días en confirmar su nivel). Se le suma a ese día y se corrigen los
//    niveles de los que siguieron. Solo en el informe: las posiciones guardadas no se tocan.
//  - Gasto que ve el cliente («used»): en un uso largo, lo que bajó el sensor; en uno corto, que gasta menos de lo que
//    el sensor puede marcar, horas trabajadas por el consumo por hora. Ver estimate().
//  - Consumo por hora: sale solo de lo que el sensor midió en los usos anteriores (FuelRate). Ver learn().
//  - Encendido: eventos ignitionOn / ignitionOff, que Traccar guarda siempre. El estado al empezar es el del último
//    evento antes del periodo. Si el equipo no tiene ignición (ningún evento y ningún reporte con «ignition»),
//    el día sale con ignitionKnown = false y la app dice «Sin dato de encendido».
public class FuelReportProvider {

    // Hasta cuántos reportes mira desde el borde del día para encontrar uno con «fuel» (bajo la zona muerta del
    // sensor el reporte llega sin litros).
    static final int EDGE_SEARCH = 20;

    // Menos que esto es redondeo, no un ajuste.
    static final double MIN_ADJUSTED = 0.5;

    // Hasta cuántos días antes se busca el consumo o la carga que un ajuste vino a completar, y cuántos días después
    // del periodo se mira por si el ajuste todavía no había llegado.
    static final int SETTLE_BACK = 7;
    static final int SETTLE_AHEAD = 4;
    // Más de esto (en escalones) no es un cierre mal medido: se recalibró o pasó otra cosa.
    static final double SETTLE_STEPS = 1.5;

    // Cuántos días antes se miran los usos medidos para saber el consumo por hora.
    static final int RATE_BACK = 60;
    // Un uso es largo si debió bajar al menos estos escalones: ahí manda el sensor.
    static final double LONG_STEPS = 2;

    interface Positions {
        // El primer (end = false) o el último (end = true) reporte con «fuel» entre from y to, o null.
        Position edge(Date from, Date to, boolean end) throws StorageException;
    }

    interface Events {
        List<Event> between(Date from, Date to) throws StorageException;

        // El último encendido o apagado antes de esa hora, o null.
        Event ignitionBefore(Date time) throws StorageException;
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
            Date from, Date to, String timezone) throws StorageException {
        reportUtils.checkPeriodLimit(from, to);
        ZoneId zone = zone(userId, timezone);
        boolean admin = !permissionsService.notAdmin(userId);
        List<FuelReportItem> result = new ArrayList<>();
        for (Device device : DeviceUtil.getAccessibleDevices(storage, userId, deviceIds, groupIds)) {
            List<FuelReportItem> items = settled(device, from, to, zone, new Date(), new Events() {
                @Override
                public List<Event> between(Date start, Date end) throws StorageException {
                    return getEvents(device.getId(), start, end);
                }

                @Override
                public Event ignitionBefore(Date time) throws StorageException {
                    return getIgnitionBefore(device.getId(), time);
                }
            }, (start, end, last) -> findEdge(device.getId(), start, end, last));
            if (!admin) {
                items.forEach(FuelReportItem::hideCalculation);
            }
            result.addAll(items);
        }
        return result;
    }

    // La zona con la que se parten los días: la que usó la pantalla, para que el Excel dé los mismos números.
    private ZoneId zone(long userId, String timezone) throws StorageException {
        if (timezone != null && !timezone.isBlank()) {
            try {
                return ZoneId.of(timezone);
            } catch (DateTimeException e) {
                throw new IllegalArgumentException("Invalid timezone");
            }
        }
        return UserUtil.getTimezone(
                permissionsService.getServer(), permissionsService.getUser(userId)).toZoneId();
    }

    // La raya más baja: por encima de ella los avisos dicen cómo va bajando, pero el tanque no está bajo.
    static double lowThreshold(Device device) {
        double[] levels = FuelLowEventHandler.parseLevels(
                device.getString("fuelLowLevels"), device.getDouble("fuelLowThreshold"));
        return levels.length > 0 ? levels[levels.length - 1] : 0;
    }

    public void getExcel(
            OutputStream output, long userId, Collection<Long> deviceIds, Collection<Long> groupIds,
            Date from, Date to, String unit, String timezone) throws StorageException, IOException {
        Collection<FuelReportItem> items = getObjects(userId, deviceIds, groupIds, from, to, timezone);
        ZoneId zone = zone(userId, timezone);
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
            double capacity = FuelSensorHandler.capacity(device);
            if (capacity <= 0 && level > 0) {
                capacity = Math.round(now / level * 1000) / 10.0;
            }
            boolean calibrated = device.hasAttribute(FuelSensorHandler.ATTRIBUTE_CURVE);
            units.add(new FuelReportExcel.Unit(device.getId(), device.getName(), state,
                    capacity, lowThreshold(device), calibrated,
                    calibrated || device.getDouble("fuelIncreaseThreshold") > 0,
                    device.getBoolean("demo")));
        }
        FuelReportExcel.write(output, permissionsService.getUser(userId).getName(),
                from, to, new Date(), zone,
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
            Positions positions, Date now) throws StorageException {

        double calibratedCapacity = FuelSensorHandler.capacity(device);
        boolean ongoing = to.after(now);
        // Con qué cerró el último día con datos; para el primero se mira el día anterior al periodo.
        Position previous = positions.edge(Date.from(from.toInstant().minus(1, ChronoUnit.DAYS)), from, true);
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
                Date segmentEnd = lastDay && ongoing && last != null ? last.getFixTime() : end;
                if (segmentEnd.after(onSince)) {
                    item.getSegments().add(new FuelReportItem.Segment(onSince, segmentEnd, lastDay && ongoing));
                }
            }

            if (first != null && last != null) {
                item.setStartTime(first.getFixTime());
                item.setEndTime(last.getFixTime());
                Position base = base(previous, first, last);
                item.setStartFuel(base.getDouble(Position.KEY_FUEL));
                item.setEndFuel(last.getDouble(Position.KEY_FUEL));
                double level = last.getDouble(Position.KEY_FUEL_LEVEL);
                if (calibratedCapacity > 0) {
                    item.setCapacity(calibratedCapacity);
                } else if (level > 0) {
                    item.setCapacity(Math.round(last.getDouble(Position.KEY_FUEL) / level * 1000) / 10.0);
                }
                double loaded;
                double lost;
                double spent;
                if (base.hasAttribute(FuelSensorHandler.KEY_LOADED)
                        && last.hasAttribute(FuelSensorHandler.KEY_LOADED)) {
                    // Calibradas en el admin: contadores como un odómetro (FuelSensorHandler), con todo lo que de
                    // verdad cargó, gastó o perdió, aunque no haya llegado al umbral del aviso.
                    loaded = counted(base, last, FuelSensorHandler.KEY_LOADED);
                    spent = counted(base, last, FuelSensorHandler.KEY_SPENT);
                    lost = counted(base, last, FuelSensorHandler.KEY_LOST);
                } else {
                    loaded = item.getLoads().stream().mapToDouble(c -> c.getAfter() - c.getBefore()).sum();
                    lost = item.getDrops().stream().mapToDouble(c -> c.getBefore() - c.getAfter()).sum();
                    // Si da negativo no se sabe por qué subió: no se inventa una carga.
                    spent = Math.max(0, item.getStartFuel() + loaded - lost - item.getEndFuel());
                }
                item.setLoaded(round(loaded));
                item.setLost(round(lost));
                item.setSpent(round(spent));
                double adjusted = item.getEndFuel() - item.getStartFuel() - loaded + spent + lost;
                item.setAdjusted(Math.abs(adjusted) >= MIN_ADJUSTED ? round(adjusted) : 0);
                long settled = last.getLong(FuelSensorHandler.KEY_SETTLED);
                if (settled != 0 && settled != base.getLong(FuelSensorHandler.KEY_SETTLED)) {
                    item.setSettledRun(new Date(settled));
                }
                item.setStep(round(FuelSensorHandler.step(device, item.getEndFuel())));
                item.setUsed(item.getSpent());
                item.setRate(last.getDouble(FuelSensorHandler.KEY_RATE));
                item.setIgnitionKnown(ignitionSeen || first.hasAttribute(Position.KEY_IGNITION));
                item.setEngineTime(item.getSegments().stream()
                        .mapToLong(s -> s.getEnd().getTime() - s.getStart().getTime()).sum());
                items.add(item);
                previous = last;
            }

            dayStart = nextDay;
        }
        return items;
    }

    // Desde dónde se cuenta el día: el cierre anterior, salvo que los contadores no se puedan seguir desde ahí
    // (la unidad se calibró o los contadores volvieron a cero en medio).
    private static Position base(Position previous, Position first, Position last) {
        if (previous == null
                || previous.hasAttribute(FuelSensorHandler.KEY_LOADED)
                != last.hasAttribute(FuelSensorHandler.KEY_LOADED)) {
            return first;
        }
        for (String key : List.of(
                FuelSensorHandler.KEY_LOADED, FuelSensorHandler.KEY_SPENT, FuelSensorHandler.KEY_LOST)) {
            if (last.getDouble(key) < previous.getDouble(key)) {
                return first;
            }
        }
        return previous;
    }

    // Los días pedidos, ya con lo que el sensor confirmó después. Mira unos días alrededor para que un día dé lo mismo
    // pedido solo que dentro de un mes.
    static List<FuelReportItem> settled(
            Device device, Date from, Date to, ZoneId zone, Date now, Events events, Positions positions)
            throws StorageException {
        Date start = from;
        Date end = to;
        if (device.hasAttribute(FuelSensorHandler.ATTRIBUTE_CURVE) && midnight(from, zone) && midnight(to, zone)) {
            start = Date.from(from.toInstant().atZone(zone).minusDays(RATE_BACK).toInstant());
            Date tomorrow = Date.from(
                    now.toInstant().atZone(zone).truncatedTo(ChronoUnit.DAYS).plusDays(1).toInstant());
            Date ahead = Date.from(to.toInstant().atZone(zone).plusDays(SETTLE_AHEAD).toInstant());
            Date limit = ahead.before(tomorrow) ? ahead : tomorrow;
            end = limit.after(to) ? limit : to;
        }
        Event before = events.ignitionBefore(start);
        Boolean initialOn = before != null ? Event.TYPE_IGNITION_ON.equals(before.getType()) : null;
        List<FuelReportItem> items =
                calculate(device, start, end, zone, events.between(start, end), initialOn, positions, now);
        settle(items);
        learn(items);
        estimate(items);
        Date firstDay = Date.from(from.toInstant().atZone(zone).truncatedTo(ChronoUnit.DAYS).toInstant());
        items.removeIf(item -> item.getDay().before(firstDay) || !item.getDay().before(to));
        return items;
    }

    private static boolean midnight(Date time, ZoneId zone) {
        ZonedDateTime value = time.toInstant().atZone(zone);
        return value.equals(value.truncatedTo(ChronoUnit.DAYS));
    }

    // Le pasa cada ajuste de un escalón al día del consumo, la carga o la pérdida que vino a completar.
    static void settle(List<FuelReportItem> items) {
        for (int i = 0; i < items.size(); i++) {
            FuelReportItem late = items.get(i);
            double adjusted = late.getAdjusted();
            if (adjusted == 0 || Math.abs(adjusted) > late.getStep() * SETTLE_STEPS) {
                continue;
            }
            long oldest = late.getDay().getTime() - SETTLE_BACK * 86_400_000L;
            int j = i;
            Date run = late.getSettledRun();
            if (run != null) {
                // el filtro dejó dicho qué consumo completó
                while (j >= 0 && items.get(j).getDay().after(run)) {
                    j--;
                }
            }
            while (run == null && j >= 0 && items.get(j).getSpent() == 0 && items.get(j).getLoaded() == 0
                    && items.get(j).getLost() == 0) {
                j--;
            }
            if (j < 0 || items.get(j).getDay().getTime() < oldest) {
                continue;
            }
            FuelReportItem day = items.get(j);
            boolean onlyUsed = day.getEngineTime() > 0 && day.getLoaded() == 0 && day.getLost() == 0;
            if ((day.getSpent() > 0 || onlyUsed) && day.getSpent() - adjusted >= 0) {
                day.setSpent(round(day.getSpent() - adjusted));
            } else if (day.getSpent() == 0 && day.getLoaded() > 0 && day.getLoaded() + adjusted >= 0) {
                day.setLoaded(round(day.getLoaded() + adjusted));
            } else if (day.getSpent() == 0 && day.getLoaded() == 0 && day.getLost() - adjusted >= 0) {
                day.setLost(round(day.getLost() - adjusted));
            } else {
                continue;
            }
            day.setRefined(true);
            for (int k = j; k <= i; k++) {
                FuelReportItem item = items.get(k);
                if (k > j) {
                    item.setStartFuel(round2(item.getStartFuel() + adjusted));
                }
                if (k < i) {
                    item.setEndFuel(round2(item.getEndFuel() + adjusted));
                }
            }
            late.setAdjusted(0);
        }
    }

    // Los litros por hora de cada día, con lo medido en los usos de los días anteriores; así un día pasado no cambia
    // con los usos de después. Si no alcanza, queda el que Traccar llevaba ese día (fuelRate), y si no, 0.
    static void learn(List<FuelReportItem> items) {
        for (FuelReportItem item : items) {
            long oldest = item.getDay().getTime() - RATE_BACK * 86_400_000L;
            FuelRate rate = new FuelRate();
            for (FuelReportItem past : items) {
                if (past == item) {
                    break;
                }
                if (past.getDay().getTime() >= oldest && past.getIgnitionKnown()) {
                    rate.addUse(past.getEngineTime() / 3_600_000.0, past.getSpent(), past.getStep());
                }
            }
            double current = rate.current(item.getStep());
            if (current > 0) {
                item.setRate(current);
                item.setRateLiters(round(rate.liters()));
                item.setRateHours(rate.hours());
            }
        }
    }

    // El gasto que ve el cliente. «shown» son los litros de usos cortos ya mostrados que el sensor aún no baja: cuando
    // baja, se descuentan para no contarlos dos veces. Nunca pasa de un escalón: con más, ya habría bajado.
    static void estimate(List<FuelReportItem> items) {
        double shown = 0;
        for (FuelReportItem item : items) {
            double spent = item.getSpent();
            double step = item.getStep();
            double expected = item.getRate() * item.getEngineTime() / 3_600_000.0;
            item.setUsed(spent);
            item.setEstimated(false);
            if (expected <= 0 || step <= 0) {
                shown = Math.max(0, shown - spent);
                continue;
            }
            double measured = Math.max(0, spent - shown);
            boolean running = item.getSegments().stream().anyMatch(FuelReportItem.Segment::getOpen);
            boolean sensor = expected >= LONG_STEPS * step
                    // con menos de un tercio de lo esperado, el sensor no lo vio (tanque por encima de lo calibrado) o
                    // todavía no termina de bajar
                    ? measured >= expected / 3 && !(running && measured < expected)
                    : measured >= expected + step;
            if (sensor) {
                item.setUsed(round(measured));
                shown = 0;
            } else {
                item.setUsed(round(expected));
                item.setEstimated(true);
                shown = Math.max(0, Math.min(step, shown + expected - spent));
            }
        }
    }

    private static double round2(double liters) {
        return Math.round(liters * 100) / 100.0;
    }

    private static double counted(Position first, Position last, String key) {
        return Math.max(0, last.getDouble(key) - first.getDouble(key));
    }

    private static double round(double liters) {
        return Math.round(liters * 10) / 10.0;
    }

}
