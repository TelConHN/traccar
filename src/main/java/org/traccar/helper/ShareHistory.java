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

import org.traccar.model.Action;
import org.traccar.model.User;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Arma la lista de enlaces de «Compartir» de un carro o grupo: los activos y los anteriores.
 *
 * <p>Qué enlaces sirven lo dicen los usuarios temporales que existen, nunca la auditoría: un enlace que
 * funciona siempre sale en la lista aunque no tenga registro. La auditoría solo agrega el nombre, los
 * correos y los que ya terminaron (Traccar borra el usuario temporal al vencer).
 */
public final class ShareHistory {

    // Atributo del usuario temporal: quién creó el enlace. Los de antes no lo tienen: se reconocen por el
    // correo, "correo:IMEI".
    public static final String KEY_OWNER = "shareOwnerId";

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_EXPIRED = "expired";
    public static final String STATUS_REMOVED = "removed";

    public static final class Entry {
        private long shareId;
        private String name;
        private Date created;
        private Date expiration;
        private Date removed;
        private String status;
        private final Set<String> emails = new LinkedHashSet<>();

        public long getShareId() {
            return shareId;
        }

        public String getName() {
            return name;
        }

        public Date getCreated() {
            return created;
        }

        public Date getExpiration() {
            return expiration;
        }

        // Cuándo se quitó, si se quitó a mano.
        public Date getRemoved() {
            return removed;
        }

        public String getStatus() {
            return status;
        }

        public List<String> getEmails() {
            return List.copyOf(emails);
        }
    }

    private ShareHistory() {
    }

    /**
     * @param actions registros share, unshare y shareEmail de una cuenta sobre un mismo carro o grupo
     * @param shares usuarios temporales de esa cuenta para ese carro o grupo
     * @return del más nuevo al más viejo
     */
    public static List<Entry> build(List<Action> actions, List<User> shares, Date now) {
        List<Entry> entries = new ArrayList<>();
        actions.stream().sorted(Comparator.comparing(Action::getActionTime)).forEach(action -> {
            long shareId = action.getLong("shareId");
            switch (action.getActionType()) {
                case LogAction.ACTION_SHARE -> {
                    Entry entry = new Entry();
                    entry.shareId = shareId;
                    entry.name = action.getString("name");
                    entry.created = action.getActionTime();
                    entry.expiration = parseDate(action.getString("expiration"));
                    entries.add(entry);
                }
                case LogAction.ACTION_UNSHARE -> {
                    Entry entry = findOpen(entries, shareId);
                    if (entry == null && shareId > 0) {
                        // Creado antes de que se guardara shareId y quitado después.
                        entry = findOpen(entries, 0);
                    }
                    if (entry != null) {
                        entry.status = STATUS_REMOVED;
                        entry.removed = action.getActionTime();
                    }
                }
                case LogAction.ACTION_SHARE_EMAIL -> {
                    Entry entry = findOpen(entries, shareId);
                    if (entry == null) {
                        entry = findOpen(entries, 0);
                    }
                    String emails = action.getString("emails");
                    if (entry != null && emails != null) {
                        entry.emails.addAll(Arrays.asList(emails.split(",")));
                    }
                }
                default -> {
                }
            }
        });

        for (User share : shares) {
            if (share.getExpirationTime() != null && !share.getExpirationTime().after(now)) {
                continue;
            }
            Entry entry = findOpen(entries, share.getId());
            if (entry == null) {
                entry = findOpen(entries, 0);
            }
            if (entry == null) {
                entry = new Entry();
                entries.add(entry);
            }
            entry.shareId = share.getId();
            entry.expiration = share.getExpirationTime();
            entry.status = STATUS_ACTIVE;
        }

        for (Entry entry : entries) {
            if (entry.status == null) {
                // Sin usuario temporal el enlace no funciona: venció, o la administración borró la cuenta.
                entry.status = entry.expiration == null || !entry.expiration.after(now)
                        ? STATUS_EXPIRED : STATUS_REMOVED;
            }
        }

        entries.sort(Comparator.comparing(
                Entry::getCreated, Comparator.nullsLast(Comparator.reverseOrder())));
        return entries;
    }

    // El último sin cerrar: antes solo podía haber uno a la vez, así que con shareId 0 es el que seguía vivo.
    private static Entry findOpen(List<Entry> entries, long shareId) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry entry = entries.get(i);
            if (entry.shareId == shareId && entry.status == null) {
                return entry;
            }
        }
        return null;
    }

    private static Date parseDate(String value) {
        if (value == null) {
            return null;
        }
        try {
            return new SimpleDateFormat(LogAction.SHARE_DATE_FORMAT).parse(value);
        } catch (ParseException e) {
            return null;
        }
    }

}
