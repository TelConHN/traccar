/*
 * Copyright 2015 - 2025 Anton Tananaev (anton@traccar.org)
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
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.LogAction;
import org.traccar.helper.model.PositionUtil;
import org.traccar.model.Device;
import org.traccar.model.Geofence;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.model.UserRestrictions;
import org.traccar.reports.CsvExportProvider;
import org.traccar.reports.GpxExportProvider;
import org.traccar.reports.KmlExportProvider;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.xml.stream.XMLStreamException;

@Path("positions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class PositionResource extends BaseResource {

    // Las descargas KML/CSV/GPX entregan el mismo historial y antes no revisaban ningún permiso de
    // reportes (ni "Deshabilitar informes").
    private static final String[] HISTORY_REPORTS = {"replay", "route"};

    @Inject
    private Config config;

    @Inject
    private LogAction actionLogger;

    @Context
    private HttpServletRequest httpRequest;

    @Inject
    private KmlExportProvider kmlExportProvider;

    @Inject
    private CsvExportProvider csvExportProvider;

    @Inject
    private GpxExportProvider gpxExportProvider;

    @GET
    public Stream<Position> getJson(
            @QueryParam("deviceId") long deviceId, @QueryParam("id") List<Long> positionIds,
            @QueryParam("geofenceId") long geofenceId, @QueryParam("from") Date from, @QueryParam("to") Date to)
            throws StorageException {
        if (!positionIds.isEmpty()) {
            permissionsService.checkRestriction(getUserId(), UserRestrictions::getDisableReports);
            var positions = new ArrayList<Position>();
            for (long positionId : positionIds) {
                Position position = storage.getObject(Position.class, new Request(
                        new Columns.All(), new Condition.Equals("id", positionId)));
                permissionsService.checkPermission(Device.class, getUserId(), position.getDeviceId());
                positions.add(position);
            }
            return positions.stream();
        } else if (deviceId > 0) {
            permissionsService.checkPermission(Device.class, getUserId(), deviceId);
            if (from != null && to != null) {
                // Historial por fechas: lo piden el recorrido (replay) y el reporte de Posiciones.
                permissionsService.checkReport(getUserId(), HISTORY_REPORTS);
                permissionsService.checkDeviceFeature(getUserId(), deviceId, ClientRestrictions.KEY_NO_HISTORY);

                // Solo una geocerca que el usuario puede ver (oficial 6d8de5307). Los administradores ven todas,
                // así que a ellos no se les exige el vínculo directo con la geocerca.
                Condition geofenceCondition = new Condition.Equals("id", geofenceId);
                if (!permissionsService.getUser(getUserId()).getAdministrator()) {
                    geofenceCondition = new Condition.And(geofenceCondition,
                            new Condition.Permission(User.class, getUserId(), Geofence.class));
                }
                Geofence geofence = geofenceId == 0 ? null : storage.getObject(Geofence.class, new Request(
                        new Columns.All(), geofenceCondition));

                List<Position> positions;
                try (var stream = PositionUtil.getPositionsStream(
                        storage, deviceId, from, to, config.getInteger(Keys.REPORT_MAX_POSITIONS))) {
                    positions = stream
                            .filter(position -> geofence == null || geofence.containsPosition(position))
                            .toList();
                }
                return downsample(positions, config.getInteger(Keys.POSITIONS_REPLAY_MAX_POINTS)).stream();
            } else {
                return storage.getObjectsStream(Position.class, new Request(
                        new Columns.All(), new Condition.LatestPositions(deviceId)));
            }
        } else {
            return PositionUtil.getLatestPositions(storage, getUserId()).stream();
        }
    }

    // Even-stride sample instead of rejecting long ranges outright — a device with an extended
    // retention period is still entitled to its full history, but a map/slider can't usefully
    // render or scrub through an unbounded number of points. Full-resolution data remains
    // available through the KML/GPX/CSV export endpoints, which don't call this method.
    private static List<Position> downsample(List<Position> positions, int maxPoints) {
        if (maxPoints <= 0 || positions.size() <= maxPoints) {
            return positions;
        }
        List<Position> result = new ArrayList<>(maxPoints);
        double stride = (double) positions.size() / maxPoints;
        for (int i = 0; i < maxPoints; i++) {
            result.add(positions.get((int) (i * stride)));
        }
        result.set(result.size() - 1, positions.get(positions.size() - 1));
        return result;
    }

    @Path("{id}")
    @DELETE
    public Response removeById(@PathParam("id") long positionId) throws StorageException {
        permissionsService.checkRestriction(getUserId(), UserRestrictions::getReadonly);

        Request request = new Request(new Columns.All(), new Condition.Equals("id", positionId));
        Position position = storage.getObject(Position.class, request);
        if (position == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        permissionsService.checkPermission(Device.class, getUserId(), position.getDeviceId());

        storage.removeObject(Position.class, request);
        actionLogger.removePositions(
                httpRequest, getUserId(), position.getDeviceId(), positionId, position.getFixTime(), null);
        return Response.status(Response.Status.NO_CONTENT).build();
    }

    @DELETE
    public Response remove(
            @QueryParam("deviceId") long deviceId,
            @QueryParam("from") Date from, @QueryParam("to") Date to) throws StorageException {
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        permissionsService.checkRestriction(getUserId(), UserRestrictions::getReadonly);

        var conditions = new LinkedList<Condition>();
        conditions.add(new Condition.Equals("deviceId", deviceId));
        conditions.add(new Condition.Between("fixTime", from, to));
        storage.removeObject(Position.class, new Request(Condition.merge(conditions)));
        actionLogger.removePositions(httpRequest, getUserId(), deviceId, 0, from, to);

        return Response.status(Response.Status.NO_CONTENT).build();
    }

    @Path("{extension:kml|kmz}")
    @GET
    public Response getKml(
            @PathParam("extension") String extension,
            @QueryParam("deviceId") long deviceId, @QueryParam("geofenceId") long geofenceId,
            @QueryParam("from") Date from, @QueryParam("to") Date to) throws StorageException {
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        permissionsService.checkReport(getUserId(), HISTORY_REPORTS);
        permissionsService.checkDeviceFeature(getUserId(), deviceId, ClientRestrictions.KEY_NO_HISTORY);
        StreamingOutput stream = output -> {
            try {
                if (extension.equals("kmz")) {
                    try (ZipOutputStream zipStream = new ZipOutputStream(output)) {
                        zipStream.putNextEntry(new ZipEntry("doc.kml"));
                        kmlExportProvider.generate(zipStream, deviceId, geofenceId, from, to);
                        zipStream.closeEntry();
                    }
                } else {
                    kmlExportProvider.generate(output, deviceId, geofenceId, from, to);
                }
            } catch (XMLStreamException | StorageException e) {
                throw new WebApplicationException(e);
            }
        };
        String mediaType = extension.equals("kmz")
                ? "application/vnd.google-earth.kmz"
                : "application/vnd.google-earth.kml+xml";
        return Response.ok(stream, mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=positions." + extension).build();
    }

    @Path("csv")
    @GET
    @Produces("text/csv")
    public Response getCsv(
            @QueryParam("deviceId") long deviceId, @QueryParam("geofenceId") long geofenceId,
            @QueryParam("from") Date from, @QueryParam("to") Date to) throws StorageException {
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        permissionsService.checkReport(getUserId(), HISTORY_REPORTS);
        permissionsService.checkDeviceFeature(getUserId(), deviceId, ClientRestrictions.KEY_NO_HISTORY);
        StreamingOutput stream = output -> {
            try {
                csvExportProvider.generate(output, getUserId(), deviceId, geofenceId, from, to);
            } catch (StorageException e) {
                throw new WebApplicationException(e);
            }
        };
        return Response.ok(stream)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=positions.csv").build();
    }

    @Path("gpx")
    @GET
    @Produces("application/gpx+xml")
    public Response getGpx(
            @QueryParam("deviceId") long deviceId, @QueryParam("geofenceId") long geofenceId,
            @QueryParam("from") Date from, @QueryParam("to") Date to) throws StorageException {
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        permissionsService.checkReport(getUserId(), HISTORY_REPORTS);
        permissionsService.checkDeviceFeature(getUserId(), deviceId, ClientRestrictions.KEY_NO_HISTORY);
        StreamingOutput stream = output -> {
            try {
                gpxExportProvider.generate(output, deviceId, geofenceId, from, to);
            } catch (XMLStreamException | StorageException e) {
                throw new WebApplicationException(e);
            }
        };
        return Response.ok(stream)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=positions.gpx").build();
    }

}
