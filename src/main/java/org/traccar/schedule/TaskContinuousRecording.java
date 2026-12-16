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
package org.traccar.schedule;

import jakarta.inject.Inject;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.media.VideoStreamManager;
import org.traccar.model.Command;
import org.traccar.session.ConnectionManager;
import org.traccar.session.DeviceSession;

public class TaskContinuousRecording implements ScheduleTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskContinuousRecording.class);

    // Check every 20 seconds
    private static final long CHECK_INTERVAL_SECONDS = 20;

    // Cooldown before re-requesting an inactive channel (45 seconds to avoid modem overload)
    private static final long COMMAND_COOLDOWN_MS = 45_000L;

    // After sending CH1, wait 20 seconds before requesting CH2
    private static final long CH2_STAGGER_MS = 20_000L;

    // Target Dashcam: device 318 (vinfast B 1575 ZNR - IMEI 860112070468451)
    private static final long[] DASHCAM_DEVICE_IDS = new long[]{318L};

    private final ConnectionManager connectionManager;
    private final VideoStreamManager streamManager;
    private final Map<String, Long> lastCommandTimes = new ConcurrentHashMap<>();

    @Inject
    public TaskContinuousRecording(
            ConnectionManager connectionManager,
            VideoStreamManager streamManager) {
        this.connectionManager = connectionManager;
        this.streamManager = streamManager;
    }

    @Override
    public void schedule(ScheduledExecutorService executor) {
        executor.scheduleWithFixedDelay(this, 30, CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public void run() {
        long now = System.currentTimeMillis();

        for (long deviceId : DASHCAM_DEVICE_IDS) {
            try {
                DeviceSession session = connectionManager.getDeviceSession(deviceId);
                if (session == null || !session.supportsLiveCommands()) {
                    continue; // Device offline or not connected to JT808 socket
                }

                boolean ch1Active = streamManager.isStreamActive(deviceId, 1);
                boolean ch2Active = streamManager.isStreamActive(deviceId, 2);

                // If BOTH channels are already streaming, do nothing
                if (ch1Active && ch2Active) {
                    return;
                }

                // If CH1 is active but CH2 is not, request CH2 with stagger
                if (ch1Active && !ch2Active) {
                    long lastCh1Cmd = lastCommandTimes.getOrDefault(deviceId + "_1", 0L);
                    long lastCh2Cmd = lastCommandTimes.getOrDefault(deviceId + "_2", 0L);

                    if (now - lastCh1Cmd >= CH2_STAGGER_MS && now - lastCh2Cmd >= COMMAND_COOLDOWN_MS) {
                        LOGGER.info("Continuous recording: CH1 stable, requesting CH2 for device {}", deviceId);
                        lastCommandTimes.put(deviceId + "_2", now);
                        streamManager.ensureStream(deviceId, 2);
                    }
                    return;
                }

                // CH1 is not active. Request CH1 only if cooldown has elapsed
                if (!ch1Active) {
                    long lastCh1Cmd = lastCommandTimes.getOrDefault(deviceId + "_1", 0L);
                    if (now - lastCh1Cmd >= COMMAND_COOLDOWN_MS) {
                        LOGGER.info("Continuous recording: requesting CH1 for device {}", deviceId);
                        lastCommandTimes.put(deviceId + "_1", now);
                        streamManager.ensureStream(deviceId, 1);
                    }
                    return;
                }

            } catch (Exception e) {
                LOGGER.warn("Continuous recording error for device {}: {}", deviceId, e.getMessage());
            }
        }
    }

}
