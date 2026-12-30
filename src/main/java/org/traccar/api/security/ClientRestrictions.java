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
package org.traccar.api.security;

import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.ExtendedModel;
import org.traccar.model.Notification;
import org.traccar.model.User;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

// Lo que la administración le habilita a cada cliente y que el cliente no puede cambiarse solo.
//
// Traccar deja que una cuenta que no es de solo lectura edite TODOS los atributos de su cuenta y
// de sus vehículos. Con eso un cliente podía darse los reportes que no pagó, el límite de
// velocidad, los anuncios o los módulos de Rutas/Transporte con una sola llamada a la API (la
// pantalla no lo ofrece, pero el servidor lo aceptaba). Las cuentas que crea el panel nacen de
// solo lectura y no podían; las viejas y las creadas a mano sí.
public final class ClientRestrictions {

    public static final String KEY_ALLOWED_REPORTS = "allowedReports";
    // Notificación que maneja Telcon (avisos de combustible): el cliente la ve y le llega, pero no la cambia.
    public static final String KEY_MANAGED = "gestionTelcon";
    private static final Set<String> FUEL_TYPES = Set.of(Event.TYPE_DEVICE_FUEL_DROP, Event.TYPE_DEVICE_FUEL_INCREASE);
    private static final String ALARM_LOW_FUEL = "lowFuel";

    // Lo que la administración le quita a un cliente desde el panel («Permisos en la app»). Va en la
    // cuenta (todos sus vehículos) o en el vehículo (todas las cuentas de cliente que lo ven); pesa
    // cualquiera de los dos. Sin recorrido: ni la repetición de rutas ni el historial de posiciones
    // de ese vehículo, que son los mismos puntos. Sin comandos: no envía ninguno, ni los guardados.
    public static final String KEY_NO_HISTORY = "sinRecorrido";
    public static final String KEY_NO_COMMANDS = "sinComandos";

    // Sin el atributo (nunca se configuró) el cliente entraba directo al recorrido: el menú lo
    // mandaba ahí. Se conserva para no quitárselo a nadie al activar el control en el servidor.
    private static final Set<String> DEFAULT_REPORTS = Set.of("replay");

    // Servicio pagado «Reportes y respaldo»: lo enciende admin-api en la cuenta cuando un contrato activo
    // lo incluye, y lo quita cuando ya no. Suma estos informes a lo que la cuenta tenga en allowedReports,
    // sin tocar esa lista: lo que la administración le dio a mano sigue igual cuando el servicio se apaga.
    // "backup" es «Mi respaldo» (ReportResource.getBackup). Combustible y registros no entran: el primero
    // es su propio servicio y el segundo es de soporte.
    public static final String KEY_REPORTS_PLAN = "reportesRespaldo";
    public static final Set<String> PLAN_REPORTS = Set.of(
            "combined", "events", "geofences", "trips", "stops", "summary", "chart", "route", "replay", "backup");

    // Solo un administrador los pone o los quita. En una cuenta que no es administradora se
    // conserva lo guardado, como con los atributos protegidos de las geocercas.
    private static final Map<Class<? extends BaseModel>, Set<String>> PROTECTED = Map.of(
            User.class, Set.of(
                    KEY_ALLOWED_REPORTS,
                    KEY_REPORTS_PLAN,
                    KEY_NO_HISTORY,
                    KEY_NO_COMMANDS,
                    "speedLimitEnabled",
                    "anunciosEnabled",
                    // Permiso de la CUENTA para bloquear el motor (lo lee admin-api en tc_users).
                    "bloqueoMotor",
                    "showDetails",
                    "billingLink",
                    "data.positionRetentionDays"),
            Device.class, Set.of(
                    KEY_NO_HISTORY,
                    KEY_NO_COMMANDS,
                    "rutas",
                    "transporte",
                    "transporteVelocidad",
                    "motorBloqueado",
                    "demo",
                    "speedLimit",
                    "speedLimitSupported",
                    "speedLimitCommand",
                    // Encendido por voltaje (IgnitionVoltageHandler): lo fija Telcon al instalar.
                    "ignitionByVoltage",
                    "ignitionVoltage",
                    // Avisos de batería (BatteryLowEventHandler): los activa Telcon desde el admin.
                    "vehicleBatteryThreshold",
                    "gpsBatteryThreshold",
                    "gpsBatteryLevelThreshold",
                    // Horas de motor en la tarjeta del vehículo: las activa Telcon desde el admin.
                    "showEngineHours",
                    // Lo que no se mueve (generador, bomba…): la app no muestra velocidad ni distancia. Se elige
                    // por vehículo en el admin (Permisos en la app).
                    "sinMovimiento",
                    // Calibración del sensor de combustible (FuelSensorHandler) y avisos de combustible.
                    "fuelPerHour",
                    "fuelSensorCurve",
                    "fuelSensorDeadZone",
                    "fuelSensorInput",
                    "fuelSensorMedian",
                    "fuelSensorOffset",
                    "fuelSensorScale",
                    "fuelDropThreshold",
                    "fuelIncreaseThreshold",
                    "fuelLowThreshold",
                    "fuelLowLevels"),
            Notification.class, Set.of(KEY_MANAGED));

    private ClientRestrictions() {
    }

    // Admite varios nombres porque dos reportes usan la misma consulta (el recorrido y Posiciones
    // piden /api/positions; la gráfica y la exportación de Posiciones, /api/reports/route).
    public static boolean reportAllowed(User user, String... reports) {
        if (user.getAdministrator()) {
            return true;
        }
        Object value = user.getAttributes().get(KEY_ALLOWED_REPORTS);
        Set<String> allowed = value == null
                ? DEFAULT_REPORTS
                : Set.copyOf(Arrays.asList(value.toString().split(",")));
        boolean plan = user.getBoolean(KEY_REPORTS_PLAN);
        return Arrays.stream(reports).anyMatch(report -> allowed.contains(report)
                || plan && PLAN_REPORTS.contains(report));
    }

    // device puede ser null (comando a un grupo): entonces solo cuenta lo de la cuenta.
    public static boolean deniedFor(User user, Device device, String key) {
        return !user.getAdministrator()
                && (user.getBoolean(key) || device != null && device.getBoolean(key));
    }

    public static boolean isManaged(BaseModel object) {
        return object instanceof Notification notification && notification.getBoolean(KEY_MANAGED);
    }

    private static boolean isFuel(Notification notification) {
        if (FUEL_TYPES.contains(notification.getType())) {
            return true;
        }
        String alarms = notification.getString("alarms");
        return Event.TYPE_ALARM.equals(notification.getType()) && alarms != null
                && Arrays.asList(alarms.split(",")).contains(ALARM_LOW_FUEL);
    }

    // Para una cuenta que no es administradora. Los avisos de combustible los maneja Telcon: el cliente no edita
    // ni borra los suyos (stored) y tampoco crea otros de combustible (entity). Lo pidió el dueño el 7 dic 2026:
    // «el cliente nos lo solicita a nosotros, en ningún momento puede cambiar».
    public static void checkNotification(BaseModel entity, BaseModel stored) {
        if (isManaged(stored)) {
            throw new SecurityException("Notification managed by administration");
        }
        if (entity instanceof Notification notification && isFuel(notification)) {
            throw new SecurityException("Fuel notifications are managed by administration");
        }
    }

    // stored == null: es nuevo, los protegidos simplemente no se aceptan.
    public static void keepProtected(BaseModel entity, BaseModel stored) {
        Set<String> keys = PROTECTED.get(entity.getClass());
        if (keys == null || !(entity instanceof ExtendedModel after)) {
            return;
        }
        ExtendedModel before = stored instanceof ExtendedModel model ? model : null;
        for (String key : keys) {
            if (before != null && before.hasAttribute(key)) {
                after.getAttributes().put(key, before.getAttributes().get(key));
            } else {
                after.getAttributes().remove(key);
            }
        }
    }

}
