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

import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.traccar.api.BaseResource;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.Device;
import org.traccar.storage.StorageException;

@Path("recordings")
public class VideoRecordingResource extends BaseResource {

    @Inject
    private Config config;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @GET
    @Path("list")
    public Response list(
            @QueryParam("deviceId") long deviceId,
            @QueryParam("channel") @DefaultValue("1") int channel,
            @QueryParam("from") String from,
            @QueryParam("to") String to) throws StorageException {

        permissionsService.checkPermission(Device.class, getUserId(), deviceId);

        String serverUrl = config.getString(Keys.MEDIA_RECORDING_SERVER_URL);
        if (serverUrl == null || serverUrl.isEmpty()) {
            return Response.ok("[]").type(MediaType.APPLICATION_JSON).build();
        }

        try {
            String url = serverUrl + "/api/recordings?deviceId=" + deviceId
                    + "&channel=" + channel
                    + (from != null ? "&from=" + from : "")
                    + (to != null ? "&to=" + to : "");

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return Response.status(response.statusCode())
                    .type(MediaType.APPLICATION_JSON)
                    .entity(response.body())
                    .build();
        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            return Response.serverError().entity(e.getMessage()).build();
        }
    }

    @GET
    @Path("play/{filename: .+}")
    public Response play(@PathParam("filename") String filename) throws StorageException {

        String serverUrl = config.getString(Keys.MEDIA_RECORDING_SERVER_URL);
        if (serverUrl == null || serverUrl.isEmpty()) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        try {
            String url = serverUrl + "/api/play/" + filename;

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET()
                    .build();

            HttpResponse<java.io.InputStream> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() == 404) {
                return Response.status(Response.Status.NOT_FOUND).build();
            }

            java.io.InputStream inputStream = response.body();
            StreamingOutput streamingOutput = output -> {
                try (inputStream) {
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    while ((bytesRead = inputStream.read(buffer)) != -1) {
                        output.write(buffer, 0, bytesRead);
                    }
                } catch (IOException e) {
                    throw new IOException("Failed to stream video", e);
                }
            };

            return Response.ok(streamingOutput, "video/mp4").build();

        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            return Response.serverError().entity(e.getMessage()).build();
        }
    }

}
