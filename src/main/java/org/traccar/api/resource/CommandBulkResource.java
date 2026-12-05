/*
 * Copyright 2026 Anton Tananaev (anton@traccar.org)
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
package org.traccar.api.resource;

import org.apache.commons.lang3.StringUtils;
import org.traccar.BaseProtocol;
import org.traccar.ServerManager;
import org.traccar.api.BaseResource;
import org.traccar.command.CommandSenderManager;
import org.traccar.database.CommandsManager;
import org.traccar.helper.LogAction;
import org.traccar.helper.model.CommandResultUtil;
import org.traccar.model.Action;
import org.traccar.model.BaseCommand;
import org.traccar.model.Command;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.model.QueuedCommand;
import org.traccar.session.ConnectionManager;
import org.traccar.session.DeviceSession;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

// Ajustes → Comandos masivos: un comando guardado a muchos equipos de una vez. Solo administración.
//
// Para no mandar dos veces lo mismo:
//   - Cada envío trae una clave (key) que arma la página al confirmar. Si llega otra vez la misma clave
//     (doble clic, la red cortó y el navegador reintentó) se devuelve el envío ya hecho sin mandar nada.
//     Las claves viven en memoria 24 h: tras reiniciar Traccar se pierden, pero la espera de abajo sigue.
//   - A un equipo que recibió el mismo comando hace menos de 30 s (por aquí o a mano, sale de la
//     auditoría) no se le vuelve a mandar: el equipo alcanza a contestar el anterior.
//   - A un equipo desconectado que ya tiene ese mismo comando en cola no se le agrega otro igual.
@Path("commands/bulk")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class CommandBulkResource extends BaseResource {

    private static final long COOLDOWN = 30_000;
    private static final long RETENTION = 24 * 60 * 60 * 1000L;
    private static final int MAX_DEVICES = 5000;
    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9-]{16,64}");
    // Un envío a la vez: dos pestañas que mandan lo mismo no pasan las dos el chequeo de los 30 s.
    private static final Object LOCK = new Object();
    private static final Map<String, Batch> BATCHES = new ConcurrentHashMap<>();

    private record Batch(
            String key, long userId, long commandId, String description, String type, Date created,
            List<Map<String, Object>> entries) {
    }

    @Inject
    private CommandsManager commandsManager;

    @Inject
    private ServerManager serverManager;

    @Inject
    private LogAction actionLogger;

    @Inject
    private ConnectionManager connectionManager;

    @Inject
    private CommandSenderManager commandSenderManager;

    @Context
    private HttpServletRequest request;

    // Todos los equipos con lo que hace falta para elegir: tipo de GPS (modelo y protocolo), si admite el
    // comando y por qué no, y cuántos segundos faltan para poder volver a mandárselo.
    @GET
    @Path("devices")
    public List<Map<String, Object>> getDevices(@QueryParam("commandId") long commandId) throws StorageException {
        permissionsService.checkAdmin(getUserId());
        Command command = loadCommand(commandId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> entry : evaluate(command, allDevices(), null).values()) {
            entry.remove("device");
            result.add(entry);
        }
        return result;
    }

    @POST
    public Response send(Map<String, Object> body) throws Exception {
        permissionsService.checkAdmin(getUserId());

        String key = Objects.toString(body.get("key"), "");
        if (!KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid key");
        }
        long commandId = body.get("commandId") instanceof Number number ? number.longValue() : 0;
        // noQueue: al que no está conectado no se le deja en cola (un bloqueo de motor entregado días
        // después, con el carro andando, corta el motor en marcha). Queda como no enviado.
        boolean noQueue = Boolean.TRUE.equals(body.get("noQueue"));
        Set<Long> deviceIds = new HashSet<>();
        if (body.get("deviceIds") instanceof Collection<?> ids) {
            for (Object id : ids) {
                if (id instanceof Number number) {
                    deviceIds.add(number.longValue());
                }
            }
        }
        if (deviceIds.isEmpty() || deviceIds.size() > MAX_DEVICES) {
            throw new IllegalArgumentException("Invalid devices");
        }

        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            BATCHES.values().removeIf(batch -> now - batch.created().getTime() > RETENTION);

            Batch existing = BATCHES.get(key);
            if (existing != null) {
                if (existing.userId() != getUserId()) {
                    throw new SecurityException("Batch belongs to another user");
                }
                // Con el mismo candado que la consulta de respuestas, que va completando estas mismas filas.
                synchronized (existing) {
                    Map<String, Object> result = status(existing);
                    result.put("replayed", true);
                    return Response.ok(result).build();
                }
            }

            Command command = loadCommand(commandId);
            String description = command.getDescription();
            Map<Long, Map<String, Object>> evaluated = evaluate(command, allDevices(), deviceIds);

            List<Map<String, Object>> entries = new ArrayList<>();
            for (long deviceId : deviceIds) {
                Map<String, Object> entry = evaluated.get(deviceId);
                if (entry == null) {
                    entry = new LinkedHashMap<>();
                    entry.put("id", deviceId);
                    entry.put("status", "skipped");
                    entry.put("reason", "notFound");
                    entries.add(entry);
                    continue;
                }
                Device device = (Device) entry.remove("device");
                if (entry.get("reason") != null) {
                    entry.put("status", "skipped");
                    entries.add(entry);
                    continue;
                }

                if (noQueue && !connected(device, command)) {
                    entry.put("status", "skipped");
                    entry.put("reason", "offline");
                    entries.add(entry);
                    continue;
                }

                Command copy = QueuedCommand.fromCommand(command).toCommand();
                copy.setDeviceId(device.getId());
                if (noQueue) {
                    // Si se desconectó justo ahora, falla en vez de quedar en cola.
                    copy.set(Command.KEY_NO_QUEUE, true);
                }
                String status;
                long queuedCommandId = 0;
                String error = null;
                try {
                    QueuedCommand queued = commandsManager.sendCommand(copy);
                    status = queued != null ? LogAction.COMMAND_QUEUED : LogAction.COMMAND_SENT;
                    queuedCommandId = queued != null ? queued.getId() : 0;
                } catch (Exception e) {
                    status = LogAction.COMMAND_FAILED;
                    error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                }
                Action action = actionLogger.bulkCommand(
                        request, getUserId(), copy, description, status, queuedCommandId, error, key, commandId);
                entry.put("status", status);
                entry.put("actionId", action.getId());
                if (error != null) {
                    entry.put("error", StringUtils.abbreviate(error, 300));
                }
                entries.add(entry);
            }
            entries.sort((a, b) -> Objects.toString(a.get("name"), "")
                    .compareToIgnoreCase(Objects.toString(b.get("name"), "")));

            Batch batch = new Batch(key, getUserId(), commandId, description, command.getType(), new Date(now),
                    entries);
            BATCHES.put(key, batch);
            return Response.ok(status(batch)).build();
        }
    }

    // Cómo va un envío: lo que pasó con cada equipo y, si ya contestó, qué respondió.
    @GET
    @Path("{key}")
    public Response get(@PathParam("key") String key) throws StorageException {
        permissionsService.checkAdmin(getUserId());
        Batch batch = BATCHES.get(key);
        if (batch == null || batch.userId() != getUserId()) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        synchronized (batch) {
            attachResults(batch);
            return Response.ok(status(batch)).build();
        }
    }

    private Command loadCommand(long commandId) throws StorageException {
        permissionsService.checkPermission(Command.class, getUserId(), commandId);
        Command command = storage.getObject(Command.class, new Request(
                new Columns.All(), new Condition.Equals("id", commandId)));
        if (command == null) {
            throw new IllegalArgumentException("Command not found");
        }
        return command;
    }

    // Todos los equipos del servidor, no solo los vinculados a la cuenta: la página es de administración y
    // una cuenta administradora no suele tener los equipos de los clientes vinculados a ella.
    private Collection<Device> allDevices() throws StorageException {
        return storage.getObjects(Device.class, new Request(new Columns.All()));
    }

    // Por equipo: id, nombre, modelo, protocolo, estado, si admite el comando (reason = por qué no) y
    // cooldown en segundos. Con protocolo conocido, los comandos que ese protocolo admite por datos o por SMS
    // (lo mismo que ofrece la pantalla de un solo equipo); sin posición todavía, ver supports().
    private Map<Long, Map<String, Object>> evaluate(
            Command command, Collection<Device> devices, Set<Long> only) throws StorageException {

        Map<Long, String> protocols = new HashMap<>();
        for (Position position : storage.getObjects(Position.class, new Request(
                new Columns.Include("deviceId", "protocol"), new Condition.LatestPositions()))) {
            protocols.put(position.getDeviceId(), position.getProtocol());
        }

        long now = System.currentTimeMillis();
        Map<Long, List<Action>> recent = new HashMap<>();
        for (Action action : storage.getObjects(Action.class, new Request(
                new Columns.All(),
                Condition.merge(List.of(
                        new Condition.Equals("actionType", "command"),
                        new Condition.Equals("objectType", "device"),
                        new Condition.Compare("actionTime", ">", new Date(now - COOLDOWN))))))) {
            if (!LogAction.COMMAND_FAILED.equals(action.getString("status"))) {
                recent.computeIfAbsent(action.getObjectId(), k -> new ArrayList<>()).add(action);
            }
        }

        Map<Long, List<QueuedCommand>> queued = new HashMap<>();
        for (QueuedCommand queuedCommand : storage.getObjects(QueuedCommand.class, new Request(new Columns.All()))) {
            queued.computeIfAbsent(queuedCommand.getDeviceId(), k -> new ArrayList<>()).add(queuedCommand);
        }

        Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
        for (Device device : devices) {
            if (only != null && !only.contains(device.getId())) {
                continue;
            }
            String protocolName = protocols.get(device.getId());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", device.getId());
            entry.put("name", device.getName());
            entry.put("model", device.getModel());
            entry.put("protocol", protocolName);
            entry.put("deviceStatus", device.getStatus());
            entry.put("lastUpdate", device.getLastUpdate());
            // Para los filtros de la página: tipo de vehículo y grupo.
            entry.put("category", device.getCategory());
            entry.put("groupId", device.getGroupId());
            entry.put("device", device);

            Map<String, String> values = commandValues(command, device);
            String reason = null;
            long cooldown = 0;
            if (device.getDisabled()) {
                reason = "disabled";
            } else if (Boolean.TRUE.equals(device.getAttributes().get("demo"))) {
                // Un vehículo simulado no tiene GPS: el bloqueo de una demo va por la pantalla del vehículo.
                reason = "demo";
            } else if (!supports(protocolName, command)) {
                reason = protocolName != null ? "unsupported" : "noPosition";
            } else if (command.getTextChannel() && StringUtils.isBlank(device.getPhone())) {
                reason = "noPhone";
            } else {
                for (Action action : recent.getOrDefault(device.getId(), List.of())) {
                    if (sameCommand(action, command, values)) {
                        cooldown = Math.max(cooldown, action.getActionTime().getTime() + COOLDOWN - now);
                    }
                }
                if (cooldown > 0) {
                    reason = "recent";
                } else {
                    for (QueuedCommand queuedCommand : queued.getOrDefault(device.getId(), List.of())) {
                        if (queuedCommand.getType().equals(command.getType())
                                && queuedCommand.getTextChannel() == command.getTextChannel()
                                && commandValues(queuedCommand, device).equals(values)) {
                            reason = "alreadyQueued";
                            break;
                        }
                    }
                }
            }
            entry.put("reason", reason);
            entry.put("cooldown", (cooldown + 999) / 1000);
            result.put(device.getId(), entry);
        }
        return result;
    }

    // Un equipo que nunca ha reportado no dice qué GPS es: por datos el comando queda en cola y se entrega
    // al conectarse (si su GPS no lo entiende, ahí se descarta); por SMS sin protocolo solo sale el texto
    // de un personalizado.
    // Si el comando le sale ahora mismo (sesión abierta, o un remitente propio como firebase) en vez de quedar
    // en cola. Por SMS no hay cola: siempre sale.
    private boolean connected(Device device, Command command) {
        if (command.getTextChannel() || commandSenderManager.getSender(device) != null) {
            return true;
        }
        DeviceSession session = connectionManager.getDeviceSession(device.getId());
        return session != null && session.supportsLiveCommands();
    }

    private boolean supports(String protocolName, Command command) {
        BaseProtocol protocol = protocolName != null ? serverManager.getProtocol(protocolName) : null;
        if (protocol == null) {
            return !command.getTextChannel() || Command.TYPE_CUSTOM.equals(command.getType());
        }
        return command.getTextChannel()
                ? protocol.getSupportedTextCommands().contains(command.getType())
                : protocol.getSupportedDataCommands().contains(command.getType());
    }

    // Los parámetros del comando tal como los deja la auditoría para este equipo ({uniqueId} ya cambiado).
    private static Map<String, String> commandValues(BaseCommand command, Device device) {
        Map<String, String> values = new TreeMap<>();
        command.getAttributes().forEach((key, value) -> {
            if (!Command.KEY_NO_QUEUE.equals(key) && value != null) {
                String text = value.toString();
                if (Command.KEY_DATA.equals(key)) {
                    text = text.replace("{uniqueId}", device.getUniqueId());
                }
                values.put(key, StringUtils.abbreviate(text, 500));
            }
        });
        return values;
    }

    private static boolean sameCommand(Action action, Command command, Map<String, String> values) {
        if (!command.getType().equals(action.getString("commandType"))
                || command.getTextChannel() != action.getBoolean("sms")) {
            return false;
        }
        for (var value : values.entrySet()) {
            if (!value.getValue().equals(action.getString("command." + value.getKey()))) {
                return false;
            }
        }
        return true;
    }

    // Se busca la respuesta con lo mismo que usa Auditoría: entran todos los comandos que se mandaron a esos
    // equipos desde el envío, para que la respuesta a uno posterior (de otro envío o a mano) no se cuente
    // como respuesta a este.
    private void attachResults(Batch batch) throws StorageException {
        Map<Long, Map<String, Object>> pending = new HashMap<>();
        for (Map<String, Object> entry : batch.entries()) {
            Object status = entry.get("status");
            if (entry.get("result") == null
                    && (LogAction.COMMAND_SENT.equals(status) || LogAction.COMMAND_QUEUED.equals(status))) {
                pending.put((Long) entry.get("actionId"), entry);
            }
        }
        if (pending.isEmpty()) {
            return;
        }
        Set<Long> deviceIds = new HashSet<>();
        pending.values().forEach(entry -> deviceIds.add((Long) entry.get("id")));

        List<Action> actions = new ArrayList<>();
        for (Action action : storage.getObjects(Action.class, new Request(
                new Columns.All(),
                Condition.merge(List.of(
                        new Condition.Equals("actionType", "command"),
                        new Condition.Equals("objectType", "device"),
                        new Condition.Compare("actionTime", ">=", new Date(batch.created().getTime() - 1000))))))) {
            if (deviceIds.contains(action.getObjectId())) {
                actions.add(action);
            }
        }
        CommandResultUtil.attach(storage, actions);

        for (Action action : actions) {
            Map<String, Object> entry = pending.get(action.getId());
            if (entry == null) {
                continue;
            }
            if (action.getQueuedSentTime() != null) {
                entry.put("deliveredTime", action.getQueuedSentTime());
            }
            if (action.getCommandResultTime() != null) {
                entry.put("result", Objects.toString(action.getCommandResult(), ""));
                entry.put("resultTime", action.getCommandResultTime());
            }
        }
    }

    private static Map<String, Object> status(Batch batch) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        int responded = 0;
        for (Map<String, Object> entry : batch.entries()) {
            counts.merge(Objects.toString(entry.get("status")), 1, Integer::sum);
            if (entry.get("result") != null) {
                responded += 1;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", batch.key());
        result.put("commandId", batch.commandId());
        result.put("description", batch.description());
        result.put("type", batch.type());
        result.put("created", batch.created());
        result.put("counts", counts);
        result.put("responded", responded);
        result.put("entries", batch.entries());
        return result;
    }

}
