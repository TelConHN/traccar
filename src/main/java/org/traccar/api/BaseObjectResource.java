/*
 * Copyright 2017 - 2026 Anton Tananaev (anton@traccar.org)
 * Copyright 2017 - 2018 Andrey Kunitsyn (andrey@traccar.org)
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
package org.traccar.api;

import org.traccar.api.security.ClientRestrictions;
import org.traccar.api.security.ServiceAccountUser;
import org.traccar.helper.LogAction;
import org.traccar.helper.ShareRevoker;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.GroupedModel;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.stream.Collectors;

public abstract class BaseObjectResource<T extends BaseModel> extends BaseResource {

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

    protected final Class<T> baseClass;

    public BaseObjectResource(Class<T> baseClass) {
        this.baseClass = baseClass;
    }

    @Path("{id}")
    @GET
    public Response getSingle(@PathParam("id") long id) throws StorageException {
        permissionsService.checkPermission(baseClass, getUserId(), id);
        T entity = storage.getObject(baseClass, new Request(
                new Columns.All(), new Condition.Equals("id", id)));
        if (entity != null) {
            return Response.ok(entity).build();
        } else {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
    }

    @POST
    public Response add(T entity) throws Exception {
        permissionsService.checkEdit(getUserId(), entity, true, false);
        if (permissionsService.notAdmin(getUserId())) {
            ClientRestrictions.checkNotification(entity, null);
            ClientRestrictions.keepProtected(entity, null);
        }

        if (entity instanceof Group group) {
            checkGroupHierarchy(group, true);
        }

        entity.setId(storage.addObject(entity, new Request(new Columns.Exclude("id"))));
        actionLogger.create(request, getUserId(), entity);

        if (getUserId() != ServiceAccountUser.ID) {
            storage.addPermission(new Permission(User.class, getUserId(), baseClass, entity.getId()));
            cacheManager.invalidatePermission(true, User.class, getUserId(), baseClass, entity.getId(), true);
            connectionManager.invalidatePermission(true, User.class, getUserId(), baseClass, entity.getId(), true);
            actionLogger.link(request, getUserId(), User.class, getUserId(), baseClass, entity.getId());
        }
        // A device created inside a group is visible right away to the users of that group.
        if (entity instanceof Device device && device.getGroupId() > 0) {
            connectionManager.refreshAllUserDevices();
        }

        return Response.ok(entity).build();
    }

    @Path("{id}")
    @PUT
    public Response update(T entity) throws Exception {
        permissionsService.checkPermission(baseClass, getUserId(), entity.getId());

        // Cómo estaba antes, para que la auditoría guarde qué cambió.
        T stored = storage.getObject(baseClass, new Request(
                new Columns.All(), new Condition.Equals("id", entity.getId())));
        // Lo que habilita la administración (reportes, módulos, límite…) se queda como estaba.
        if (permissionsService.notAdmin(getUserId())) {
            ClientRestrictions.checkNotification(entity, stored);
            ClientRestrictions.keepProtected(entity, stored);
        }

        boolean skipReadonly = false;
        if (entity instanceof User after) {
            User before = (User) stored;
            permissionsService.checkUserUpdate(getUserId(), before, after);
            skipReadonly = permissionsService.getUser(getUserId())
                    .compare(after, "notificationTokens", "termsAccepted")
                    || managesOther(after.getId());
        }

        permissionsService.checkEdit(getUserId(), entity, false, skipReadonly);

        if (entity instanceof Group group) {
            checkGroupHierarchy(group, false);
        }

        storage.updateObject(entity, new Request(
                new Columns.Exclude("id"),
                new Condition.Equals("id", entity.getId())));
        if (entity instanceof User user) {
            if (user.getHashedPassword() != null) {
                storage.updateObject(entity, new Request(
                        new Columns.Include("hashedPassword", "salt"),
                        new Condition.Equals("id", entity.getId())));
            }
        }
        cacheManager.invalidateObject(true, entity.getClass(), entity.getId(), ObjectOperation.UPDATE);
        actionLogger.edit(request, getUserId(), stored, entity);
        // Moving a device or a group to another group changes which devices users see through groups.
        if ((entity instanceof Device || entity instanceof Group)
                && stored instanceof GroupedModel before && entity instanceof GroupedModel after
                && before.getGroupId() != after.getGroupId()) {
            connectionManager.refreshAllUserDevices();
            shareRevoker.revokeOrphans();
        }

        return Response.ok(entity).build();
    }

    // Una cuenta de cliente es de solo lectura (no edita vehículos ni geocercas), pero puede crear a
    // sus conductores (UserResource.add no mira readonly). Sin esto los creaba y después no podía
    // cambiarles el nombre, la contraseña ni borrarlos: «Write access denied». Solo vale para un
    // usuario que no es uno mismo y que ya pasó checkPermission, o sea uno que gestiona; lo que no
    // puede cambiar (administrador, límites, readonly) lo siguen frenando checkUserUpdate y
    // ClientRestrictions.keepProtected.
    private boolean managesOther(long targetUserId) {
        return baseClass == User.class && targetUserId != getUserId();
    }

    void checkGroupHierarchy(Group group, boolean addition) throws StorageException {
        if (group.getGroupId() > 0) {
            Map<Long, Long> parents;
            try (var groups = storage.getObjectsStream(
                    Group.class, new Request(new Columns.Include("id", "groupId")))) {
                parents = groups.collect(Collectors.toMap(Group::getId, Group::getGroupId));
            }
            parents.put(addition ? 0L : group.getId(), group.getGroupId());
            for (long parentId : parents.values()) {
                int depth = 1;
                while (parentId > 0) {
                    if (++depth > Storage.MAX_GROUP_DEPTH) {
                        throw new IllegalArgumentException("Maximum group depth exceeded");
                    }
                    parentId = parents.getOrDefault(parentId, 0L);
                }
            }
        }
    }

    @Path("{id}")
    @DELETE
    public Response remove(@PathParam("id") long id) throws Exception {
        permissionsService.checkPermission(baseClass, getUserId(), id);
        permissionsService.checkEdit(getUserId(), baseClass, false, baseClass == User.class && managesOther(id));

        T stored = storage.getObject(baseClass, new Request(
                new Columns.All(), new Condition.Equals("id", id)));
        if (permissionsService.notAdmin(getUserId())) {
            ClientRestrictions.checkNotification(null, stored);
        }
        storage.removeObject(baseClass, new Request(new Condition.Equals("id", id)));
        cacheManager.invalidateObject(true, baseClass, id, ObjectOperation.DELETE);

        actionLogger.remove(request, getUserId(), baseClass, id, stored);
        if (baseClass == Group.class) {
            connectionManager.refreshAllUserDevices();
        }
        if (baseClass == Group.class || baseClass == User.class) {
            shareRevoker.revokeOrphans();
        }

        return Response.noContent().build();
    }

}
