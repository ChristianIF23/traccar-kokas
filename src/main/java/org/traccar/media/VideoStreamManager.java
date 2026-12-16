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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.Command;
import org.traccar.session.ConnectionManager;
import org.traccar.session.DeviceSession;

@Singleton
public class VideoStreamManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(VideoStreamManager.class);

    private final Map<String, DeviceStream> streams = new ConcurrentHashMap<>();
    private final Map<String, Long> lastFrameTimes = new ConcurrentHashMap<>();
    private final Map<String, Long> lastRequestTimes = new ConcurrentHashMap<>();

    @Inject
    private ConnectionManager connectionManager;

    @Inject
    private VideoRecordingForwarder recordingForwarder;


    @Inject
    public VideoStreamManager() {}

    public void ensureStream(long deviceId, int channel) {
        if (!isStreamActive(deviceId, channel)) {
            String key = deviceId + "_" + channel;
            Long lastReq = lastRequestTimes.get(key);
            long now = System.currentTimeMillis();
            // 30 seconds cooldown to allow JC181 to connect & send keyframe without resetting its encoder
            if (lastReq == null || (now - lastReq > 30000)) {
                lastRequestTimes.put(key, now);
                if (connectionManager != null) {
                    DeviceSession session = connectionManager.getDeviceSession(deviceId);
                    if (session != null && session.supportsLiveCommands()) {
                        Command cmd = new Command();
                        cmd.setDeviceId(deviceId);
                        cmd.setType(Command.TYPE_VIDEO_START);
                        cmd.set(Command.KEY_INDEX, channel);
                        session.sendCommand(cmd);
                        LOGGER.info("VideoStreamManager: requested videoStart for device {} channel {}",
                                deviceId, channel);
                    }
                }
            }
        }
    }

    public void handleFrame(
            long deviceId, int channel, ByteBuf nalData, long timestamp, boolean isKeyFrame, int payloadType) {
        lastFrameTimes.put(deviceId + "_" + channel, System.currentTimeMillis());
        DeviceStream stream = streams.computeIfAbsent(
                deviceId + "_" + channel, k -> new DeviceStream(deviceId, channel, recordingForwarder));
        stream.addFrame(nalData, timestamp, isKeyFrame, payloadType);
    }

    public void finishPendingSegment(long deviceId, int channel) {
        DeviceStream stream = streams.get(deviceId + "_" + channel);
        if (stream != null) {
            stream.finishPendingSegment();
        }
    }

    public boolean isStreamActive(long deviceId, int channel) {
        Long lastTime = lastFrameTimes.get(deviceId + "_" + channel);
        // Video frames arrive multiple times per second; if no frame for 10s, stream is inactive
        return lastTime != null && (System.currentTimeMillis() - lastTime < 10000);
    }

    public boolean hasSegments(long deviceId, int channel) {
        DeviceStream stream = streams.get(deviceId + "_" + channel);
        return stream != null && stream.hasSegments();
    }

    public String getPlaylist(long deviceId, int channel) {
        DeviceStream stream = streams.get(deviceId + "_" + channel);
        return stream != null ? stream.getPlaylist() : DeviceStream.EMPTY_PLAYLIST;
    }

    public void removeStream(long deviceId, int channel) {
        lastFrameTimes.remove(deviceId + "_" + channel);
        DeviceStream stream = streams.remove(deviceId + "_" + channel);
        if (stream != null) {
            stream.release();
        }
    }

    public ByteBuf getSegment(long deviceId, int channel, int index) {
        DeviceStream stream = streams.get(deviceId + "_" + channel);
        return stream != null ? stream.getSegment(index) : null;
    }

    static class DeviceStream {

        private final VideoStreamWriter writer = new VideoStreamWriter();
        private final LinkedHashMap<Integer, ByteBuf> segments = new LinkedHashMap<>();
        private final LinkedHashMap<Integer, Double> segmentDurations = new LinkedHashMap<>();
        private ByteBuf currentSegment;
        private int segmentIndex;
        private long firstTimestamp;
        private long segmentStartTimestamp;
        private long lastFrameTime;

        private final long deviceId;
        private final int channel;
        private final VideoRecordingForwarder forwarder;

        DeviceStream(long deviceId, int channel, VideoRecordingForwarder forwarder) {
            this.deviceId = deviceId;
            this.channel = channel;
            this.forwarder = forwarder;
        }

        private void purgeStaleSegments() {
            if (currentSegment != null) {
                currentSegment.release();
                currentSegment = null;
            }
            for (ByteBuf buf : segments.values()) {
                if (buf != null) {
                    buf.release();
                }
            }
            segments.clear();
            segmentDurations.clear();
            firstTimestamp = 0;
        }

        synchronized void addFrame(ByteBuf nalData, long timestamp, boolean isKeyFrame, int payloadType) {
            long now = System.currentTimeMillis();
            if (lastFrameTime > 0 && (now - lastFrameTime > 12000)) {
                // Gap of > 12 seconds: stream was interrupted, purge stale segments to avoid PTS jump & player freeze
                LOGGER.info("DeviceStream [dev {} ch {}]: Stream gap detected ({}ms), purging stale segments",
                        deviceId, channel, now - lastFrameTime);
                purgeStaleSegments();
            }

            if (firstTimestamp == 0) {
                firstTimestamp = timestamp;
            }
            lastFrameTime = now;

            // Finalize previous segment on every keyframe boundary
            if (isKeyFrame && currentSegment != null && currentSegment.readableBytes() > 0) {
                finalizeSegment(timestamp);
            }

            // Only start a segment when we see a KeyFrame (IDR),
            // because MPEG-TS player requires PAT/PMT/IDR at the start of each segment.
            if (currentSegment == null) {
                if (!isKeyFrame) {
                    return; // Wait for keyframe to start new segment
                }
                currentSegment = Unpooled.buffer();
                segmentStartTimestamp = timestamp;
            }

            long pts = timestamp >= firstTimestamp ? (timestamp - firstTimestamp) : 0;
            writer.write(currentSegment, nalData, pts, isKeyFrame, payloadType);
        }

        synchronized void finishPendingSegment() {
            if (currentSegment != null && currentSegment.readableBytes() > 3000) {
                finalizeSegment(System.currentTimeMillis());
            }
        }

        private void finalizeSegment(long currentTimestamp) {
            if (currentSegment == null || currentSegment.readableBytes() == 0) {
                return;
            }

            double duration = Math.max(1.0, (currentTimestamp - segmentStartTimestamp) / 1000.0);
            if (duration > 10.0) {
                duration = 3.0;
            }

            int idx = segmentIndex++;
            segments.put(idx, currentSegment);
            segmentDurations.put(idx, duration);

            if (forwarder != null && forwarder.isEnabled()) {
                byte[] tsData = new byte[currentSegment.readableBytes()];
                currentSegment.getBytes(currentSegment.readerIndex(), tsData);
                forwarder.forwardSegment(deviceId, channel, tsData, System.currentTimeMillis());
            }

            currentSegment = null;

            // Keep sliding window of 5 segments (~10-15s buffer for tight real-time sync)
            while (segments.size() > 5) {
                Integer oldest = segments.keySet().iterator().next();
                ByteBuf buf = segments.remove(oldest);
                if (buf != null) {
                    buf.release();
                }
                segmentDurations.remove(oldest);
            }
        }

        synchronized void release() {
            purgeStaleSegments();
        }

        static final String EMPTY_PLAYLIST =
                "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n";

        synchronized boolean hasSegments() {
            long now = System.currentTimeMillis();
            if (lastFrameTime > 0 && (now - lastFrameTime > 12000)) {
                purgeStaleSegments();
                return false;
            }
            return !segments.isEmpty();
        }

        synchronized String getPlaylist() {
            long now = System.currentTimeMillis();
            if (lastFrameTime > 0 && (now - lastFrameTime > 12000)) {
                // Stream has been inactive for > 12 seconds: DO NOT serve old minutes-ago segments!
                purgeStaleSegments();
                return EMPTY_PLAYLIST;
            }

            if (segments.isEmpty()) {
                return EMPTY_PLAYLIST;
            }

            int firstIndex = segments.keySet().iterator().next();

            StringBuilder sb = new StringBuilder();
            sb.append("#EXTM3U\n");
            sb.append("#EXT-X-VERSION:3\n");
            sb.append("#EXT-X-TARGETDURATION:6\n");
            sb.append("#EXT-X-MEDIA-SEQUENCE:").append(firstIndex).append("\n");

            for (Map.Entry<Integer, ByteBuf> entry : segments.entrySet()) {
                int key = entry.getKey();
                double dur = segmentDurations.getOrDefault(key, 3.0);
                sb.append(String.format(java.util.Locale.US, "#EXTINF:%.3f,\n", dur));
                sb.append(key).append(".ts\n");
            }

            return sb.toString();
        }

        synchronized ByteBuf getSegment(int index) {
            return segments.get(index);
        }
    }

}
