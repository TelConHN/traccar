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

import org.traccar.api.BaseResource;
import org.traccar.api.signature.TokenManager;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.LogAction;
import org.traccar.helper.ShareHistory;
import org.traccar.helper.model.UserUtil;
import org.traccar.mail.MailManager;
import org.traccar.model.Action;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.notification.TextTemplateFormatter;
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
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

// Cada enlace es un usuario temporal de solo lectura con permiso sobre un único carro o grupo. Se puede tener
// varios a la vez y cada quien ve y quita solo los suyos.
@Path("share/{type: device|group}/{objectId}")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ShareResource extends BaseResource {

    private static final int MAX_ACTIVE = 20;
    private static final int MAX_NAME_LENGTH = 60;
    private static final int MAX_EMAILS = 5;
    // Los correos salen del buzón de la empresa: sin tope, una cuenta podría usarlo para mandar spam.
    private static final int MAX_EMAILS_PER_DAY = 50;
    static final long HISTORY_DAYS = 365;
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+'-]{1,64}@[A-Za-z0-9.-]{1,100}\\.[A-Za-z]{2,}");

    @Inject
    private Config config;

    @Inject
    private TokenManager tokenManager;

    @Inject
    private CacheManager cacheManager;

    @Inject
    private ConnectionManager connectionManager;

    @Inject
    private MailManager mailManager;

    @Inject
    private TextTemplateFormatter textTemplateFormatter;

    @Inject
    private LogAction actionLogger;

    @Context
    private HttpServletRequest request;

    @PathParam("type")
    private String type;

    @PathParam("objectId")
    private long objectId;

    public record ShareLink(
            long id, String name, Date created, Date expiration, Date removed, String status,
            List<String> emails, String token) {
    }

    public record EmailResult(List<String> sent, List<String> failed) {
    }

    private Class<? extends BaseModel> objectClass() {
        return type.equals("group") ? Group.class : Device.class;
    }

    private User checkOwner() throws StorageException {
        if (permissionsService.getServer().getBoolean(Keys.DEVICE_SHARE_DISABLE.getKey())) {
            throw new SecurityException("Sharing is disabled");
        }
        User user = permissionsService.getUser(getUserId());
        if (user.getTemporary()) {
            throw new SecurityException("Temporary user");
        }
        return user;
    }

    private BaseModel getSharedObject(User user) throws StorageException {
        // La administración ve todos los carros aunque no los tenga vinculados.
        Condition condition = new Condition.Equals("id", objectId);
        if (!user.getAdministrator()) {
            condition = new Condition.And(
                    condition, new Condition.Permission(User.class, user.getId(), objectClass()));
        }
        BaseModel object = storage.getObject(objectClass(), new Request(new Columns.All(), condition));
        if (object == null) {
            throw new WebApplicationException(Response.Status.NOT_FOUND);
        }
        return object;
    }

    private static String objectName(BaseModel object) {
        return object instanceof Device device ? device.getName() : ((Group) object).getName();
    }

    private static boolean isOwner(User user, User share) {
        if (share.hasAttribute(ShareHistory.KEY_OWNER)) {
            return share.getLong(ShareHistory.KEY_OWNER) == user.getId();
        }
        return share.getEmail().startsWith(user.getEmail() + ":");
    }

    private List<User> getShares(User user) throws StorageException {
        return storage.getObjects(User.class, new Request(
                new Columns.All(),
                new Condition.And(
                        new Condition.Equals("temporary", true),
                        new Condition.Permission(User.class, objectClass(), objectId).excludeGroups())))
                .stream().filter(share -> isOwner(user, share)).toList();
    }

    private static boolean isActive(User share) {
        return share.getExpirationTime() == null || share.getExpirationTime().after(new Date());
    }

    private User getShare(User user, long shareId) throws StorageException {
        return getShares(user).stream().filter(share -> share.getId() == shareId).findFirst()
                .orElseThrow(() -> new WebApplicationException(Response.Status.NOT_FOUND));
    }

    private List<Action> getActions(User user, String actionType, Date from) throws StorageException {
        return storage.getObjects(Action.class, new Request(
                new Columns.All(),
                Condition.merge(List.of(
                        new Condition.Equals("actionType", actionType),
                        new Condition.Equals("userId", user.getId()),
                        new Condition.Compare("actionTime", ">", from)))));
    }

    private String createToken(User share) throws StorageException, GeneralSecurityException, IOException {
        return tokenManager.generateToken(share.getId(), share.getExpirationTime());
    }

    @GET
    public List<ShareLink> get() throws StorageException, GeneralSecurityException, IOException {
        User user = checkOwner();
        getSharedObject(user);

        Date from = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(HISTORY_DAYS));
        List<Action> actions = new ArrayList<>();
        for (String actionType : List.of(
                LogAction.ACTION_SHARE, LogAction.ACTION_UNSHARE, LogAction.ACTION_SHARE_EMAIL)) {
            for (Action action : getActions(user, actionType, from)) {
                if (type.equals(action.getObjectType()) && action.getObjectId() == objectId) {
                    actions.add(action);
                }
            }
        }

        List<User> shares = getShares(user);
        List<ShareLink> result = new ArrayList<>();
        for (ShareHistory.Entry entry : ShareHistory.build(actions, shares, new Date())) {
            String token = null;
            if (entry.getStatus().equals(ShareHistory.STATUS_ACTIVE)) {
                token = createToken(shares.stream()
                        .filter(share -> share.getId() == entry.getShareId()).findFirst().orElseThrow());
            }
            result.add(new ShareLink(
                    entry.getShareId(), entry.getName(), entry.getCreated(), entry.getExpiration(),
                    entry.getRemoved(), entry.getStatus(), entry.getEmails(), token));
        }
        return result;
    }

    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @POST
    public ShareLink add(
            @FormParam("expiration") Date expiration,
            @FormParam("name") String name) throws StorageException, GeneralSecurityException, IOException {

        User user = checkOwner();
        BaseModel object = getSharedObject(user);

        if (expiration == null || !expiration.after(new Date())) {
            throw new IllegalArgumentException("La fecha en que deja de funcionar tiene que ser futura.");
        }
        if (user.getExpirationTime() != null && user.getExpirationTime().before(expiration)) {
            expiration = user.getExpirationTime();
        }
        if (getShares(user).stream().filter(ShareResource::isActive).count() >= MAX_ACTIVE) {
            throw new IllegalArgumentException(
                    "Ya hay " + MAX_ACTIVE + " enlaces activos. Quite alguno que no use para crear otro.");
        }

        String code = UUID.randomUUID().toString().substring(0, 8);
        User share = new User();
        share.setName(objectName(object));
        if (object instanceof Device device) {
            share.setEmail(user.getEmail() + ":" + device.getUniqueId() + ":" + code);
        } else {
            share.setEmail(user.getEmail() + ":" + type + ":" + object.getId() + ":" + code);
        }
        share.setExpirationTime(expiration);
        share.setTemporary(true);
        share.setReadonly(true);
        share.setLimitCommands(user.getLimitCommands() || !config.getBoolean(Keys.WEB_SHARE_DEVICE_COMMANDS));
        share.setDisableReports(user.getDisableReports() || !config.getBoolean(Keys.WEB_SHARE_DEVICE_REPORTS));
        // Solo el id: los atributos le llegan a quien abre el enlace. El nombre y los correos van en la auditoría.
        share.set(ShareHistory.KEY_OWNER, user.getId());

        share.setId(storage.addObject(share, new Request(new Columns.Exclude("id"))));
        storage.addPermission(new Permission(User.class, share.getId(), objectClass(), objectId));

        String label = name != null ? name.trim() : "";
        if (label.length() > MAX_NAME_LENGTH) {
            label = label.substring(0, MAX_NAME_LENGTH);
        }
        actionLogger.share(request, getUserId(), objectClass(), objectId, expiration, share.getId(), label);

        return new ShareLink(
                share.getId(), label.isEmpty() ? null : label, new Date(), expiration, null,
                ShareHistory.STATUS_ACTIVE, List.of(), createToken(share));
    }

    @Path("{shareId}")
    @DELETE
    public Response remove(@PathParam("shareId") long shareId) throws Exception {
        User user = checkOwner();
        getSharedObject(user);
        User share = getShare(user, shareId);
        storage.removeObject(User.class, new Request(new Condition.Equals("id", shareId)));
        cacheManager.invalidateObject(true, User.class, shareId, ObjectOperation.DELETE);
        // Quien lo tenga abierto en este momento también deja de recibir la ubicación.
        connectionManager.refreshUserDevices(shareId);
        actionLogger.unshare(request, getUserId(), objectClass(), objectId, share.getExpirationTime(), shareId);
        return Response.noContent().build();
    }

    @Path("{shareId}/email")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @POST
    public EmailResult sendEmail(
            @PathParam("shareId") long shareId,
            @FormParam("email") List<String> values) throws Exception {

        User user = checkOwner();
        BaseModel object = getSharedObject(user);
        User share = getShare(user, shareId);
        if (!isActive(share)) {
            throw new IllegalArgumentException("Ese enlace ya venció.");
        }
        if (!mailManager.getEmailEnabled()) {
            throw new IllegalArgumentException("El envío de correos no está disponible.");
        }

        // Clave en minúsculas para no mandarle dos veces al mismo.
        Map<String, String> emails = new LinkedHashMap<>();
        for (String value : values) {
            String email = value.trim();
            if (!EMAIL.matcher(email).matches()) {
                throw new IllegalArgumentException("Este correo no está bien escrito: " + email);
            }
            emails.putIfAbsent(email.toLowerCase(Locale.ROOT), email);
        }
        if (emails.isEmpty() || emails.size() > MAX_EMAILS) {
            throw new IllegalArgumentException(
                    "Escriba al menos un correo y no más de " + MAX_EMAILS + " a la vez.");
        }

        Date dayAgo = new Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1));
        long sentToday = getActions(user, LogAction.ACTION_SHARE_EMAIL, dayAgo).stream()
                .map(action -> action.getString("emails"))
                .filter(sent -> sent != null)
                .mapToLong(sent -> sent.split(",").length)
                .sum();
        if (sentToday + emails.size() > MAX_EMAILS_PER_DAY) {
            throw new IllegalArgumentException(
                    "Ya se enviaron muchos correos hoy. Puede copiar el enlace o mandarlo por WhatsApp.");
        }

        var server = permissionsService.getServer();
        var velocityContext = textTemplateFormatter.prepareContext(server, new User());
        velocityContext.put("token", createToken(share));
        velocityContext.put("language", UserUtil.getLanguage(server, user));
        velocityContext.put("timezone", UserUtil.getTimezone(server, user));
        velocityContext.put("ownerName", singleLine(user.getName()));
        velocityContext.put("objectName", singleLine(objectName(object)));
        velocityContext.put("expiration", share.getExpirationTime());
        var message = textTemplateFormatter.formatMessage(velocityContext, "shareLink", false);

        Map<String, CompletableFuture<Void>> pending = new LinkedHashMap<>();
        for (String email : emails.values()) {
            // Un usuario solo con el correo: sale por el buzón de la empresa, no por el SMTP propio de nadie.
            User recipient = new User();
            recipient.setEmail(email);
            pending.put(email, mailManager.sendMessage(recipient, true, message.subject(), message.body()));
        }
        List<String> sent = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (var entry : pending.entrySet()) {
            try {
                entry.getValue().get();
                sent.add(entry.getKey());
            } catch (ExecutionException e) {
                failed.add(entry.getKey());
            }
        }
        actionLogger.shareEmail(request, getUserId(), objectClass(), objectId, shareId, sent, failed);
        return new EmailResult(sent, failed);
    }

    // El nombre va en el asunto del correo.
    private static String singleLine(String value) {
        return value != null ? value.replaceAll("\\s+", " ").trim() : "";
    }

}
