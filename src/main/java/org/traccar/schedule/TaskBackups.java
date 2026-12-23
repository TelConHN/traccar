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
package org.traccar.schedule;

import com.google.inject.Injector;
import com.google.inject.servlet.RequestScoper;
import com.google.inject.servlet.ServletScopes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.api.security.ClientRestrictions;
import org.traccar.model.User;
import org.traccar.reports.BackupReportProvider;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Guarda, día por día, el respaldo de cada cuenta con el servicio «Reportes y respaldo» (ver BackupReportProvider).
 *
 * <p>Corre cada hora pero casi nunca trabaja: un día ya guardado se salta con solo ver que su carpeta existe. El
 * trabajo real es una vez al día por cuenta, de madrugada, y de a una cuenta y un día a la vez, con una pausa entre
 * días, para no competir con el rastreo. Si el servidor estuvo apagado, en la siguiente vuelta se pone al día con lo
 * que la retención todavía conserva.
 */
public class TaskBackups extends SingleScheduleTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskBackups.class);

    private static final long CHECK_PERIOD_MINUTES = 60;
    private static final long PAUSE_BETWEEN_DAYS_MS = 200;
    private static final String RETENTION_KEY = "data.positionRetentionDays";

    private final Storage storage;
    private final Injector injector;

    @Inject
    public TaskBackups(Storage storage, Injector injector) {
        this.storage = storage;
        this.injector = injector;
    }

    @Override
    public void schedule(ScheduledExecutorService executor) {
        executor.scheduleAtFixedRate(this, 5, CHECK_PERIOD_MINUTES, TimeUnit.MINUTES);
    }

    private static Integer retentionOf(User user) {
        Object value = user.getAttributes().get(RETENTION_KEY);
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? null : Integer.valueOf(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public void run() {
        RequestScoper scope = ServletScopes.scopeRequest(Map.of());
        try (RequestScoper.CloseableScope ignored = scope.open()) {
            BackupReportProvider provider = injector.getInstance(BackupReportProvider.class);
            Instant now = Instant.now();
            var users = storage.getObjects(User.class, new Request(new Columns.All()));
            for (User user : users) {
                if (!user.getBoolean(ClientRestrictions.KEY_REPORTS_PLAN) || user.getDisabled()) {
                    continue;
                }
                ZoneId zone = provider.zoneOf(user);
                for (LocalDate day : BackupReportProvider.daysToBuild(now, zone, retentionOf(user))) {
                    if (provider.isBuilt(user.getId(), day)) {
                        continue;
                    }
                    try {
                        provider.buildDay(user, day, zone);
                    } catch (Exception e) {
                        // Un día que falla no frena a los demás ni a las otras cuentas; se reintenta en la siguiente
                        // vuelta porque no quedó guardado.
                        LOGGER.warn("Respaldo: falló el día {} de la cuenta {}", day, user.getId(), e);
                    }
                    Thread.sleep(PAUSE_BETWEEN_DAYS_MS);
                }
            }
            provider.cleanup(now, users.stream().map(User::getId).collect(Collectors.toSet()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOGGER.warn("Respaldo: error en la vuelta", e);
        }
    }

}
