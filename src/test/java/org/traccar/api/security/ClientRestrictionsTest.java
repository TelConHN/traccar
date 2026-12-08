package org.traccar.api.security;

import org.junit.jupiter.api.Test;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Notification;
import org.traccar.model.User;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ClientRestrictionsTest {

    private static User client(String allowedReports) {
        User user = new User();
        if (allowedReports != null) {
            // Directo al mapa como lo deja el JSON de la API: set() descarta la cadena vacía
            // («ningún reporte»).
            user.getAttributes().put(ClientRestrictions.KEY_ALLOWED_REPORTS, allowedReports);
        }
        return user;
    }

    @Test
    public void testUnconfiguredClientKeepsReplayOnly() {
        assertTrue(ClientRestrictions.reportAllowed(client(null), "replay"));
        assertFalse(ClientRestrictions.reportAllowed(client(null), "trips"));
        assertFalse(ClientRestrictions.reportAllowed(client(null), "logs"));
    }

    @Test
    public void testConfiguredReports() {
        User user = client("trips,summary");
        assertTrue(ClientRestrictions.reportAllowed(user, "trips"));
        assertTrue(ClientRestrictions.reportAllowed(user, "route", "summary"));
        assertFalse(ClientRestrictions.reportAllowed(user, "replay", "route"));
        assertFalse(ClientRestrictions.reportAllowed(client(""), "replay"));
    }

    @Test
    public void testAdministratorAlwaysAllowed() {
        User user = client("");
        user.setAdministrator(true);
        assertTrue(ClientRestrictions.reportAllowed(user, "events"));
    }

    @Test
    public void testClientCannotGrantItselfServices() {
        User stored = client("trips");
        User sent = client("trips,events,combined");
        sent.set("bloqueoMotor", true);
        sent.set("speedLimitEnabled", true);
        sent.set("mapFollow", true);
        ClientRestrictions.keepProtected(sent, stored);
        assertEquals("trips", sent.getString(ClientRestrictions.KEY_ALLOWED_REPORTS));
        assertFalse(sent.hasAttribute("bloqueoMotor"));
        assertFalse(sent.hasAttribute("speedLimitEnabled"));
        // Lo que no es un permiso sí lo cambia el cliente.
        assertTrue(sent.getBoolean("mapFollow"));
    }

    @Test
    public void testClientCannotDropWhatItWasGiven() {
        User stored = client(null);
        stored.set("bloqueoMotor", true);
        User sent = client(null);
        ClientRestrictions.keepProtected(sent, stored);
        assertTrue(sent.getBoolean("bloqueoMotor"));
    }

    @Test
    public void testNewObjectsStartWithoutProtectedAttributes() {
        Device device = new Device();
        device.set("transporte", true);
        device.set("speedLimit", 40.0);
        device.set("color", "red");
        ClientRestrictions.keepProtected(device, null);
        assertNull(device.getAttributes().get("transporte"));
        assertNull(device.getAttributes().get("speedLimit"));
        assertEquals("red", device.getString("color"));
    }

    @Test
    public void testClientCannotChangeIgnitionOrFuelSetup() {
        Device stored = new Device();
        stored.set("ignitionByVoltage", true);
        stored.set("ignitionVoltage", 13.3);
        stored.set("fuelSensorCurve", "0:0,100:400");
        Device sent = new Device();
        sent.set("ignitionByVoltage", false);
        sent.set("ignitionVoltage", 11.0);
        sent.set("fuelSensorCurve", "0:0,100:900");
        sent.set("fuelDropThreshold", 1.0);
        ClientRestrictions.keepProtected(sent, stored);
        assertTrue(sent.getBoolean("ignitionByVoltage"));
        assertEquals(13.3, sent.getDouble("ignitionVoltage"));
        assertEquals("0:0,100:400", sent.getString("fuelSensorCurve"));
        assertNull(sent.getAttributes().get("fuelDropThreshold"));
    }

    private static Notification notification(String type, String alarms, boolean managed) {
        Notification notification = new Notification();
        notification.setType(type);
        if (alarms != null) {
            notification.set("alarms", alarms);
        }
        if (managed) {
            notification.set(ClientRestrictions.KEY_MANAGED, true);
        }
        return notification;
    }

    @Test
    public void testClientCannotTouchManagedNotifications() {
        Notification managed = notification(Event.TYPE_ALARM, "lowFuel", true);
        assertThrows(SecurityException.class, () -> ClientRestrictions.checkNotification(null, managed));
        assertThrows(SecurityException.class, () -> ClientRestrictions.checkNotification(
                notification(Event.TYPE_GEOFENCE_ENTER, null, false), managed));
    }

    @Test
    public void testClientCannotCreateFuelNotifications() {
        assertThrows(SecurityException.class, () -> ClientRestrictions.checkNotification(
                notification(Event.TYPE_DEVICE_FUEL_DROP, null, false), null));
        assertThrows(SecurityException.class, () -> ClientRestrictions.checkNotification(
                notification(Event.TYPE_ALARM, "sos,lowFuel", false), null));
        // Sus otros avisos los sigue manejando él.
        ClientRestrictions.checkNotification(notification(Event.TYPE_ALARM, "sos,powerCut", false), null);
        ClientRestrictions.checkNotification(notification(Event.TYPE_IGNITION_ON, null, false),
                notification(Event.TYPE_IGNITION_ON, null, false));
    }

    @Test
    public void testClientCannotMarkNotificationAsManaged() {
        Notification sent = notification(Event.TYPE_IGNITION_ON, null, true);
        ClientRestrictions.keepProtected(sent, notification(Event.TYPE_IGNITION_ON, null, false));
        assertFalse(sent.getBoolean(ClientRestrictions.KEY_MANAGED));
    }

    @Test
    public void testFeatureDeniedByAccountOrDevice() {
        String key = ClientRestrictions.KEY_NO_COMMANDS;
        Device free = new Device();
        Device blocked = new Device();
        blocked.set(key, true);

        User user = client(null);
        assertFalse(ClientRestrictions.deniedFor(user, free, key));
        assertTrue(ClientRestrictions.deniedFor(user, blocked, key));
        assertFalse(ClientRestrictions.deniedFor(user, null, key));
        assertFalse(ClientRestrictions.deniedFor(user, blocked, ClientRestrictions.KEY_NO_HISTORY));

        user.set(key, true);
        assertTrue(ClientRestrictions.deniedFor(user, free, key));
        assertTrue(ClientRestrictions.deniedFor(user, null, key));

        user.setAdministrator(true);
        assertFalse(ClientRestrictions.deniedFor(user, blocked, key));
    }

    @Test
    public void testClientCannotLiftItsOwnRestrictions() {
        User stored = client(null);
        stored.set(ClientRestrictions.KEY_NO_HISTORY, true);
        User sent = client(null);
        sent.set(ClientRestrictions.KEY_NO_COMMANDS, true);
        ClientRestrictions.keepProtected(sent, stored);
        assertTrue(sent.getBoolean(ClientRestrictions.KEY_NO_HISTORY));
        assertFalse(sent.hasAttribute(ClientRestrictions.KEY_NO_COMMANDS));

        Device storedDevice = new Device();
        storedDevice.set(ClientRestrictions.KEY_NO_COMMANDS, true);
        Device sentDevice = new Device();
        ClientRestrictions.keepProtected(sentDevice, storedDevice);
        assertTrue(sentDevice.getBoolean(ClientRestrictions.KEY_NO_COMMANDS));
    }

}
