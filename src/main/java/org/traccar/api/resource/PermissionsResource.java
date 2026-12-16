/*
 * Copyright 2017 - 2026 Anton Tananaev (anton@traccar.org)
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

import org.traccar.api.BaseResource;
import org.traccar.api.security.ClientRestrictions;
import org.traccar.helper.LogAction;
import org.traccar.helper.ShareRevoker;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Geofence;
import org.traccar.model.Group;
import org.traccar.model.LinkedDevice;
import org.traccar.model.Notification;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.model.UserRestrictions;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

@Path("permissions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class PermissionsResource extends BaseResource {

    @Inject
    private CacheManager cacheManager;

    @Inject
    private ConnectionManager connectionManager;

    @Inject
    private LogAction actionLogger;

    @Inject
    private ShareRevoker shareRevoker;

    @Context
    private HttpServletRequest request;

    private void checkPermission(Permission permission) throws StorageException {
        if (permissionsService.notAdmin(getUserId())) {
            permissionsService.checkPermission(permission.getOwnerClass(), getUserId(), permission.getOwnerId());
            permissionsService.checkPermission(permission.getPropertyClass(), getUserId(), permission.getPropertyId());
            // Las notificaciones que maneja Telcon no se vinculan ni se desvinculan desde la cuenta del cliente.
            if (permission.getPropertyClass() == Notification.class) {
                ClientRestrictions.checkNotification(null, storage.getObject(Notification.class, new Request(
                        new Columns.All(), new Condition.Equals("id", permission.getPropertyId()))));
            }
        }
    }

    private void checkPermissionTypes(List<LinkedHashMap<String, Long>> entities) {
        Set<String> keys = null;
        for (LinkedHashMap<String, Long> entity: entities) {
            if (keys != null & !entity.keySet().equals(keys)) {
                throw new WebApplicationException(Response.status(Response.Status.BAD_REQUEST).build());
            }
            keys = entity.keySet();
        }
    }

    private void checkDeviceHierarchy(long deviceId, long linkedDeviceId) throws StorageException {
        var links = storage.getPermissions(Device.class, LinkedDevice.class);
        var pending = new ArrayDeque<Long>();
        var visited = new HashSet<Long>();
        pending.add(linkedDeviceId);
        while (!pending.isEmpty()) {
            long currentId = pending.removeLast();
            if (currentId == deviceId) {
                throw new IllegalArgumentException("Device link cycle detected");
            }
            if (visited.add(currentId)) {
                links.stream().filter(link -> link.getOwnerId() == currentId)
                        .map(Permission::getPropertyId).forEach(pending::add);
            }
        }
    }

    @GET
    public List<Permission> get(@Context UriInfo uriInfo) throws StorageException {
        permissionsService.checkAdmin(getUserId());
        String[] parameters = uriInfo.getRequestUri().getQuery().split("&");
        String[] owner = parameters[0].split("=");
        String[] property = parameters[1].split("=");
        Class<? extends BaseModel> ownerClass = Permission.getKeyClass(owner[0]);
        long ownerId = Long.parseLong(owner[1]);
        Class<? extends BaseModel> propertyClass = Permission.getKeyClass(property[0]);
        long propertyId = Long.parseLong(property[1]);
        return storage.getPermissions(ownerClass, ownerId, propertyClass, propertyId);
    }

    // Links that change which devices a user sees: the user's open connections start or stop
    // receiving those devices right away instead of after reconnecting.
    private void refreshConnections(Set<Long> userIds) throws StorageException {
        for (long userId : userIds) {
            connectionManager.refreshUserDevices(userId);
        }
    }

    private static boolean changesVisibleDevices(Permission permission) {
        return permission.getOwnerClass() == User.class
                && (permission.getPropertyClass() == Device.class || permission.getPropertyClass() == Group.class);
    }

    @Path("bulk")
    @POST
    public Response add(List<LinkedHashMap<String, Long>> entities) throws Exception {
        permissionsService.checkRestriction(getUserId(), UserRestrictions::getReadonly);
        checkPermissionTypes(entities);
        Set<Long> affectedUsers = new HashSet<>();
        for (LinkedHashMap<String, Long> entity: entities) {
            Permission permission = new Permission(entity);
            checkPermission(permission);
            if (permission.getOwnerClass().equals(Device.class)
                    && permission.getPropertyClass().equals(LinkedDevice.class)) {
                checkDeviceHierarchy(permission.getOwnerId(), permission.getPropertyId());
            }
            storage.addPermission(permission);
            if (changesVisibleDevices(permission)) {
                affectedUsers.add(permission.getOwnerId());
            }
            cacheManager.invalidatePermission(
                    true,
                    permission.getOwnerClass(), permission.getOwnerId(),
                    permission.getPropertyClass(), permission.getPropertyId(),
                    true);
            actionLogger.link(request, getUserId(),
                    permission.getOwnerClass(), permission.getOwnerId(),
                    permission.getPropertyClass(), permission.getPropertyId());
            if (permission.getOwnerClass() == User.class && permission.getPropertyClass() == Device.class) {
                autoAssignGeofences(permission.getOwnerId(), permission.getPropertyId());
            }
        }
        refreshConnections(affectedUsers);
        return Response.noContent().build();
    }

    // Carro nuevo de un usuario: recibe las geocercas de ese usuario que el administrador marcó
    // como "agregar sola a los carros nuevos" (Geofence.KEY_AUTO_USERS). Sin esa marca no se toca nada.
    private void autoAssignGeofences(long userId, long deviceId) throws Exception {
        String userKey = String.valueOf(userId);
        for (Permission link : storage.getPermissions(User.class, userId, Geofence.class, 0)) {
            Geofence geofence = storage.getObject(Geofence.class, new Request(
                    new Columns.All(), new Condition.Equals("id", link.getPropertyId())));
            String autoUsers = geofence != null ? geofence.getString(Geofence.KEY_AUTO_USERS) : null;
            if (autoUsers == null || !Arrays.asList(autoUsers.split(",")).contains(userKey)) {
                continue;
            }
            if (!storage.getPermissions(Device.class, deviceId, Geofence.class, geofence.getId()).isEmpty()) {
                continue;
            }
            storage.addPermission(new Permission(Device.class, deviceId, Geofence.class, geofence.getId()));
            cacheManager.invalidatePermission(true, Device.class, deviceId, Geofence.class, geofence.getId(), true);
            actionLogger.link(request, getUserId(), Device.class, deviceId, Geofence.class, geofence.getId());
        }
    }

    @POST
    public Response add(LinkedHashMap<String, Long> entity) throws Exception {
        return add(Collections.singletonList(entity));
    }

    @DELETE
    @Path("bulk")
    public Response remove(List<LinkedHashMap<String, Long>> entities) throws Exception {
        permissionsService.checkRestriction(getUserId(), UserRestrictions::getReadonly);
        checkPermissionTypes(entities);
        Set<Long> affectedUsers = new HashSet<>();
        for (LinkedHashMap<String, Long> entity: entities) {
            Permission permission = new Permission(entity);
            checkPermission(permission);
            storage.removePermission(permission);
            if (changesVisibleDevices(permission)) {
                affectedUsers.add(permission.getOwnerId());
            }
            cacheManager.invalidatePermission(
                    true,
                    permission.getOwnerClass(), permission.getOwnerId(),
                    permission.getPropertyClass(), permission.getPropertyId(),
                    false);
            actionLogger.unlink(request, getUserId(),
                    permission.getOwnerClass(), permission.getOwnerId(),
                    permission.getPropertyClass(), permission.getPropertyId());
        }
        refreshConnections(affectedUsers);
        if (!affectedUsers.isEmpty()) {
            shareRevoker.revokeOrphans();
        }
        return Response.noContent().build();
    }

    @DELETE
    public Response remove(LinkedHashMap<String, Long> entity) throws Exception {
        return remove(Collections.singletonList(entity));
    }

}
