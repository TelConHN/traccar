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
package org.traccar.api.resource;

import org.traccar.api.BaseResource;
import org.traccar.config.Keys;
import org.traccar.helper.LogAction;
import org.traccar.helper.ShareHistory;
import org.traccar.model.Action;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

// Reporte de enlaces compartidos: los de todos los carros y grupos a la vez. Cada cuenta ve los suyos y la
// administración los de todas. No lleva el token: con él se podría abrir el enlace de otra persona.
@Path("share/report")
@Produces(MediaType.APPLICATION_JSON)
public class ShareReportResource extends BaseResource {

    private static final String MISSING = "Ya no está en la cuenta";

    private record Key(long ownerId, String type, long objectId) {
    }

    private static final class Records {
        private final List<Action> actions = new ArrayList<>();
        private final List<User> shares = new ArrayList<>();
    }

    public record ShareRow(
            long id, String objectType, long objectId, String objectName, String ownerName,
            String name, Date created, Date expiration, Date removed, String status, List<String> emails) {
    }

    @GET
    public List<ShareRow> get() throws StorageException {
        if (permissionsService.getServer().getBoolean(Keys.DEVICE_SHARE_DISABLE.getKey())) {
            throw new SecurityException("Sharing is disabled");
        }
        User user = permissionsService.getUser(getUserId());
        if (user.getTemporary()) {
            throw new SecurityException("Temporary user");
        }
        boolean admin = user.getAdministrator();

        Map<Long, User> owners = new HashMap<>();
        Map<String, Long> ownersByEmail = new HashMap<>();
        if (admin) {
            for (User owner : storage.getObjects(User.class, new Request(
                    new Columns.Include("id", "name", "email")))) {
                owners.put(owner.getId(), owner);
                ownersByEmail.put(owner.getEmail(), owner.getId());
            }
        } else {
            owners.put(user.getId(), user);
            ownersByEmail.put(user.getEmail(), user.getId());
        }

        Map<Key, Records> groups = new LinkedHashMap<>();
        Date from = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(ShareResource.HISTORY_DAYS));
        for (String actionType : List.of(
                LogAction.ACTION_SHARE, LogAction.ACTION_UNSHARE, LogAction.ACTION_SHARE_EMAIL)) {
            List<Condition> conditions = new ArrayList<>();
            conditions.add(new Condition.Equals("actionType", actionType));
            conditions.add(new Condition.Compare("actionTime", ">", from));
            if (!admin) {
                conditions.add(new Condition.Equals("userId", user.getId()));
            }
            for (Action action : storage.getObjects(Action.class, new Request(
                    new Columns.All(), Condition.merge(conditions)))) {
                groups.computeIfAbsent(
                        new Key(action.getUserId(), action.getObjectType(), action.getObjectId()),
                        key -> new Records()).actions.add(action);
            }
        }

        for (User share : storage.getObjects(User.class, new Request(
                new Columns.All(), new Condition.Equals("temporary", true)))) {
            Long ownerId = ownerId(share, ownersByEmail);
            if (ownerId == null || !admin && ownerId != user.getId()) {
                continue;
            }
            for (Permission link : storage.getPermissions(User.class, share.getId(), Device.class, 0)) {
                groups.computeIfAbsent(
                        new Key(ownerId, "device", link.getPropertyId()), key -> new Records()).shares.add(share);
            }
            for (Permission link : storage.getPermissions(User.class, share.getId(), Group.class, 0)) {
                groups.computeIfAbsent(
                        new Key(ownerId, "group", link.getPropertyId()), key -> new Records()).shares.add(share);
            }
        }

        Map<Long, String> devices = new HashMap<>();
        for (Device device : getObjects(Device.class, user)) {
            devices.put(device.getId(), device.getName());
        }
        Map<Long, String> deviceGroups = new HashMap<>();
        for (Group group : getObjects(Group.class, user)) {
            deviceGroups.put(group.getId(), group.getName());
        }

        Date now = new Date();
        List<ShareRow> result = new ArrayList<>();
        groups.forEach((key, group) -> {
            String objectName = (key.type().equals("group") ? deviceGroups : devices)
                    .getOrDefault(key.objectId(), MISSING);
            User owner = owners.get(key.ownerId());
            String ownerName = owner != null ? owner.getName() : "Cuenta eliminada";
            for (ShareHistory.Entry entry : ShareHistory.build(group.actions, group.shares, now)) {
                result.add(new ShareRow(
                        entry.getShareId(), key.type(), key.objectId(), objectName, ownerName,
                        entry.getName(), entry.getCreated(), entry.getExpiration(), entry.getRemoved(),
                        entry.getStatus(), entry.getEmails()));
            }
        });
        result.sort(Comparator.comparing(ShareRow::created, Comparator.nullsLast(Comparator.reverseOrder())));
        return result;
    }

    // Los enlaces de antes no guardan quién los creó: se sabe por el correo, "correo:IMEI".
    private static Long ownerId(User share, Map<String, Long> ownersByEmail) {
        if (share.hasAttribute(ShareHistory.KEY_OWNER)) {
            return share.getLong(ShareHistory.KEY_OWNER);
        }
        int separator = share.getEmail().indexOf(':');
        return separator > 0 ? ownersByEmail.get(share.getEmail().substring(0, separator)) : null;
    }

    private <T extends BaseModel> List<T> getObjects(Class<T> clazz, User user) throws StorageException {
        Columns columns = new Columns.Include("id", "name");
        return storage.getObjects(clazz, user.getAdministrator()
                ? new Request(columns)
                : new Request(columns, new Condition.Permission(User.class, user.getId(), clazz)));
    }

}
