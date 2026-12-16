/*
 * Copyright 2015 - 2026 Anton Tananaev (anton@traccar.org)
 * Copyright 2016 Gabor Somogyi (gabor.g.somogyi@gmail.com)
 * Copyright 2017 Andrey Kunitsyn (andrey@traccar.org)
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.BaseProtocol;
import org.traccar.ServerManager;
import org.traccar.api.ExtendedObjectResource;
import org.traccar.api.security.ClientRestrictions;
import org.traccar.command.CommandSender;
import org.traccar.command.CommandSenderManager;
import org.traccar.database.CommandsManager;
import org.traccar.helper.LogAction;
import org.traccar.helper.QuickCommand;
import org.traccar.helper.model.CommandResultUtil;
import org.traccar.helper.model.DeviceUtil;
import org.traccar.model.Action;
import org.traccar.model.Command;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.Position;
import org.traccar.model.QueuedCommand;
import org.traccar.model.Typed;
import org.traccar.model.User;
import org.traccar.model.UserRestrictions;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path("commands")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class CommandResource extends ExtendedObjectResource<Command> {

    private static final Logger LOGGER = LoggerFactory.getLogger(CommandResource.class);

    @Inject
    private CommandsManager commandsManager;

    @Inject
    private ServerManager serverManager;

    @Inject
    private LogAction actionLogger;

    @Inject
    private CommandSenderManager commandSenderManager;

    @Context
    private HttpServletRequest request;

    public CommandResource() {
        super(Command.class, "description", List.of("description"));
    }

    // Cuántas órdenes hacia atrás se busca la última de puertas.
    private static final int QUICK_HISTORY = 200;

    private BaseProtocol getDeviceProtocol(long deviceId) throws StorageException {
        Position position = storage.getObject(Position.class, new Request(
                new Columns.All(), new Condition.LatestPositions(deviceId)));
        if (position != null) {
            return serverManager.getProtocol(position.getProtocol());
        } else {
            return null;
        }
    }

    @GET
    @Path("send")
    public Collection<Command> get(@QueryParam("deviceId") long deviceId) throws StorageException {
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        return getSavedCommands(deviceId, false);
    }

    private List<Command> getSavedCommands(long deviceId, boolean anyOwner) throws StorageException {
        BaseProtocol protocol = getDeviceProtocol(deviceId);

        List<Condition> conditions = new ArrayList<>();
        conditions.add(new Condition.Permission(Device.class, deviceId, baseClass));
        if (!anyOwner) {
            conditions.add(new Condition.Permission(User.class, getUserId(), baseClass));
        }
        var commands = storage.getObjects(baseClass, new Request(
                new Columns.All(), Condition.merge(conditions), new Order("description")));

        return commands.stream().filter(command -> {
            String type = command.getType();
            if (protocol != null) {
                return command.getTextChannel() && protocol.getSupportedTextCommands().contains(type)
                        || !command.getTextChannel() && protocol.getSupportedDataCommands().contains(type);
            } else {
                return type.equals(Command.TYPE_CUSTOM);
            }
        }).toList();
    }

    /**
     * Botones de motor y puertas de la tarjeta: qué comando guardado usa cada uno en este vehículo (solo los que
     * tiene asignados) y la última orden de puertas entregada. De las puertas el equipo no reporta cómo quedaron,
     * solo recibe un pulso; del motor sí, y eso va en cada posición.
     */
    @GET
    @Path("quick")
    public Map<String, Object> quick(@QueryParam("deviceId") long deviceId) throws StorageException {
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        permissionsService.checkDeviceFeature(getUserId(), deviceId, ClientRestrictions.KEY_NO_COMMANDS);

        Map<String, Object> result = new LinkedHashMap<>();
        for (Command command : getSavedCommands(deviceId, !permissionsService.notAdmin(getUserId()))) {
            QuickCommand quick = QuickCommand.of(command.getType(), command.getDescription());
            if (quick != null) {
                // Con dos iguales asignados gana el de tipo propio, que es el del protocolo del equipo.
                if (Command.TYPE_CUSTOM.equals(command.getType())) {
                    result.putIfAbsent(quick.name(), command.getId());
                } else {
                    result.put(quick.name(), command.getId());
                }
            }
        }

        if (result.containsKey(QuickCommand.DOORS_OPEN.name())
                || result.containsKey(QuickCommand.DOORS_CLOSE.name())) {
            List<Action> actions = new ArrayList<>(storage.getObjects(Action.class, new Request(
                    new Columns.All(),
                    Condition.merge(List.of(
                            new Condition.Equals("actionType", "command"),
                            new Condition.Equals("objectType", "device"),
                            new Condition.Equals("objectId", deviceId))),
                    new Order("id", true, QUICK_HISTORY))));
            CommandResultUtil.attach(storage, actions);
            Action last = null;
            for (Action action : actions) {
                String status = action.getString("status");
                boolean delivered = LogAction.COMMAND_SENT.equals(status) || action.getQueuedSentTime() != null;
                if (delivered && getDoors(action) != null
                        && (last == null || deliveryTime(action).after(deliveryTime(last)))) {
                    last = action;
                }
            }
            if (last != null) {
                Map<String, Object> doors = new LinkedHashMap<>();
                doors.put("closed", getDoors(last) == QuickCommand.DOORS_CLOSE);
                doors.put("time", deliveryTime(last));
                doors.put("result", last.getCommandResult());
                result.put("lastDoors", doors);
            }
        }
        return result;
    }

    private static Date deliveryTime(Action action) {
        return action.getQueuedSentTime() != null ? action.getQueuedSentTime() : action.getActionTime();
    }

    private static QuickCommand getDoors(Action action) {
        QuickCommand quick = QuickCommand.of(
                action.getString("commandType"), action.getString("commandDescription"));
        return quick == QuickCommand.DOORS_OPEN || quick == QuickCommand.DOORS_CLOSE ? quick : null;
    }

    @POST
    @Path("send")
    public Response send(Command entity, @QueryParam("groupId") long groupId) throws Exception {
        if (entity.getId() > 0) {
            permissionsService.checkPermission(baseClass, getUserId(), entity.getId());
            long deviceId = entity.getDeviceId();
            boolean noQueue = entity.getBoolean(Command.KEY_NO_QUEUE);
            entity = storage.getObject(baseClass, new Request(
                    new Columns.All(), new Condition.Equals("id", entity.getId())));
            entity.setDeviceId(deviceId);
            // Los botones de motor y puertas lo piden: entregado horas después, al reconectarse el equipo,
            // abriría las puertas o cortaría el motor cuando nadie lo espera.
            if (noQueue) {
                entity.set(Command.KEY_NO_QUEUE, true);
            }
        } else {
            permissionsService.checkRestriction(getUserId(), UserRestrictions::getLimitCommands);
        }

        // «Sin comandos» del panel. El video de las cámaras también va por un comando (StreamPage),
        // pero es ver, no mandarle algo al equipo: no se corta con esto.
        boolean video = entity.getType() != null && entity.getType().startsWith("video");
        if (!video) {
            permissionsService.checkDeviceFeature(
                    getUserId(), groupId > 0 ? 0 : entity.getDeviceId(), ClientRestrictions.KEY_NO_COMMANDS);
        }

        if (groupId > 0) {
            permissionsService.checkPermission(Group.class, getUserId(), groupId);
            var devices = DeviceUtil.getAccessibleDevices(storage, getUserId(), List.of(), List.of(groupId));
            User user = permissionsService.getUser(getUserId());
            List<QueuedCommand> queuedCommands = new ArrayList<>();
            for (Device device : devices) {
                if (!video && ClientRestrictions.deniedFor(user, device, ClientRestrictions.KEY_NO_COMMANDS)) {
                    continue;
                }
                Command command = QueuedCommand.fromCommand(entity).toCommand();
                command.setDeviceId(device.getId());
                QueuedCommand queuedCommand = sendAndLog(command, groupId, entity.getDescription());
                if (queuedCommand != null) {
                    queuedCommands.add(queuedCommand);
                }
            }
            if (!queuedCommands.isEmpty()) {
                return Response.accepted(queuedCommands).build();
            }
        } else {
            permissionsService.checkPermission(Device.class, getUserId(), entity.getDeviceId());
            QueuedCommand queuedCommand = sendAndLog(entity, 0, entity.getDescription());
            if (queuedCommand != null) {
                return Response.accepted(queuedCommand).build();
            }
        }

        return Response.ok(entity).build();
    }

    // Antes solo quedaba en auditoría el comando que salía en el momento, y sin decir cuál era: el que
    // quedaba en cola (equipo desconectado) o fallaba no dejaba rastro.
    private QueuedCommand sendAndLog(Command command, long groupId, String description) throws Exception {
        QueuedCommand queuedCommand;
        try {
            queuedCommand = commandsManager.sendCommand(command);
        } catch (Exception e) {
            actionLogger.command(
                    request, getUserId(), groupId, command, description, LogAction.COMMAND_FAILED, 0, e.getMessage());
            throw e;
        }
        if (queuedCommand != null) {
            actionLogger.command(
                    request, getUserId(), groupId, command, description,
                    LogAction.COMMAND_QUEUED, queuedCommand.getId(), null);
        } else {
            actionLogger.command(
                    request, getUserId(), groupId, command, description, LogAction.COMMAND_SENT, 0, null);
        }
        return queuedCommand;
    }

    @GET
    @Path("types")
    public Collection<Typed> get(
            @QueryParam("deviceId") long deviceId,
            @QueryParam("textChannel") boolean textChannel) throws StorageException {
        if (deviceId != 0) {
            permissionsService.checkPermission(Device.class, getUserId(), deviceId);

            Device device = storage.getObject(Device.class, new Request(
                    new Columns.All(), new Condition.Equals("id", deviceId)));
            CommandSender sender = commandSenderManager.getSender(device);
            if (sender != null) {
                return sender.getSupportedCommands().stream().map(Typed::new).toList();
            }

            BaseProtocol protocol = getDeviceProtocol(deviceId);
            if (protocol != null) {
                if (textChannel) {
                    return protocol.getSupportedTextCommands().stream().map(Typed::new).toList();
                } else {
                    return protocol.getSupportedDataCommands().stream().map(Typed::new).toList();
                }
            } else {
                return List.of(new Typed(Command.TYPE_CUSTOM));
            }
        } else {
            List<Typed> result = new ArrayList<>();
            Field[] fields = Command.class.getDeclaredFields();
            for (Field field : fields) {
                if (Modifier.isStatic(field.getModifiers()) && field.getName().startsWith("TYPE_")) {
                    try {
                        result.add(new Typed(field.get(null).toString()));
                    } catch (IllegalArgumentException | IllegalAccessException error) {
                        LOGGER.warn("Get command types error", error);
                    }
                }
            }
            return result;
        }
    }

}
