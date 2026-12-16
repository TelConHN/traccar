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
package org.traccar.helper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Group;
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
import java.util.List;

/**
 * Corta los enlaces de «Compartir» de quien ya no tiene el carro. El enlace es un usuario temporal con su propio
 * permiso: sin esto, al quitarle el carro a una cuenta (baja, traspaso, cambio de GPS) sus enlaces lo seguían
 * mostrando hasta vencer.
 */
public class ShareRevoker {

    private static final Logger LOGGER = LoggerFactory.getLogger(ShareRevoker.class);

    private final Storage storage;
    private final CacheManager cacheManager;
    private final ConnectionManager connectionManager;
    private final LogAction actionLogger;

    @Inject
    public ShareRevoker(
            Storage storage, CacheManager cacheManager, ConnectionManager connectionManager, LogAction actionLogger) {
        this.storage = storage;
        this.cacheManager = cacheManager;
        this.connectionManager = connectionManager;
        this.actionLogger = actionLogger;
    }

    /**
     * Revisa todos los enlaces. Son pocos (solo los que no han vencido), así que no hace falta saber qué cambió.
     * No lanza: lo que pidió el usuario ya se hizo, y la revisión de cada hora lo vuelve a intentar.
     */
    public void revokeOrphans() {
        try {
            for (User share : storage.getObjects(User.class, new Request(
                    new Columns.All(), new Condition.Equals("temporary", true)))) {
                try {
                    revokeIfOrphan(share);
                } catch (Exception e) {
                    LOGGER.warn("Failed to check share {}", share.getId(), e);
                }
            }
        } catch (StorageException e) {
            LOGGER.warn("Failed to check shares", e);
        }
    }

    private void revokeIfOrphan(User share) throws Exception {
        long ownerId;
        User owner;
        if (share.hasAttribute(ShareHistory.KEY_OWNER)) {
            ownerId = share.getLong(ShareHistory.KEY_OWNER);
            owner = getOwner(new Condition.Equals("id", ownerId));
        } else {
            // Los de antes solo dicen el correo. Si ya no existe pudo haberlo cambiado: no se toca, y vence solo.
            int separator = share.getEmail().indexOf(':');
            owner = separator > 0
                    ? getOwner(new Condition.Equals("email", share.getEmail().substring(0, separator))) : null;
            if (owner == null) {
                return;
            }
            ownerId = owner.getId();
        }
        // La administración ve todos los carros aunque no los tenga vinculados.
        if (owner != null && owner.getAdministrator()) {
            return;
        }
        for (var clazz : List.of(Device.class, Group.class)) {
            for (Permission link : storage.getPermissions(User.class, share.getId(), clazz, 0)) {
                if (owner == null || !hasAccess(ownerId, clazz, link.getPropertyId())) {
                    revoke(share, ownerId, clazz, link.getPropertyId());
                    return;
                }
            }
        }
    }

    private User getOwner(Condition condition) throws StorageException {
        return storage.getObject(User.class, new Request(new Columns.Include("id", "administrator"), condition));
    }

    // Directo o por un grupo.
    private boolean hasAccess(long ownerId, Class<? extends BaseModel> clazz, long objectId) throws StorageException {
        return storage.getObject(clazz, new Request(
                new Columns.Include("id"),
                new Condition.And(
                        new Condition.Equals("id", objectId),
                        new Condition.Permission(User.class, ownerId, clazz)))) != null;
    }

    private void revoke(User share, long ownerId, Class<? extends BaseModel> clazz, long objectId) throws Exception {
        storage.removeObject(User.class, new Request(new Condition.Equals("id", share.getId())));
        cacheManager.invalidateObject(true, User.class, share.getId(), ObjectOperation.DELETE);
        // Quien lo tenga abierto en este momento también deja de recibir la ubicación.
        connectionManager.refreshUserDevices(share.getId());
        actionLogger.unshareAutomatic(ownerId, clazz, objectId, share.getExpirationTime(), share.getId());
        LOGGER.info("Share {} removed: user {} no longer has access to {} {}",
                share.getId(), ownerId, clazz.getSimpleName(), objectId);
    }

}
