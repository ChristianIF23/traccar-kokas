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
package org.traccar.media;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;

@Singleton
public class VideoRecordingForwarder {

    private static final Logger LOGGER = LoggerFactory.getLogger(VideoRecordingForwarder.class);

    private final String serverUrl;
    private final HttpClient httpClient;
    private final ExecutorService executor;

    @Inject
    public VideoRecordingForwarder(Config config) {
        this.serverUrl = config.getString(Keys.MEDIA_RECORDING_SERVER_URL);
        if (this.serverUrl != null && !this.serverUrl.isBlank()) {
            this.httpClient = HttpClient.newHttpClient();
            this.executor = Executors.newCachedThreadPool();
        } else {
            this.httpClient = null;
            this.executor = null;
        }
    }

    public boolean isEnabled() {
        return serverUrl != null && !serverUrl.isBlank() && executor != null && httpClient != null;
    }

    public void forwardSegment(long deviceId, int channel, byte[] tsData, long segmentStartTime) {
        if (!isEnabled()) {
            return;
        }
        executor.submit(() -> {
            try {
                String url = serverUrl + "/api/ingest/" + deviceId + "/" + channel + "?ts=" + segmentStartTime;
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Content-Type", "video/mp2t")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(tsData))
                        .build();
                httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            } catch (Exception e) {
                LOGGER.warn("Failed to forward recording segment for device {} channel {}: {}",
                        deviceId, channel, e.getMessage());
            }
        });
    }

}
