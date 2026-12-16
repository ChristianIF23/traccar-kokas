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
package org.traccar.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import jakarta.inject.Inject;
import java.net.SocketAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.BaseProtocolDecoder;
import org.traccar.Protocol;
import org.traccar.database.DeviceLookupService;
import org.traccar.helper.BitUtil;
import org.traccar.media.VideoStreamManager;
import org.traccar.model.Device;

public class Jt1078ProtocolDecoder extends BaseProtocolDecoder {

    private static final Logger LOGGER = LoggerFactory.getLogger(Jt1078ProtocolDecoder.class);

    private DeviceLookupService deviceLookupService;
    private VideoStreamManager streamManager;

    private CompositeByteBuf frameBuffer;
    private int frameDataType;
    private long frameTimestamp;
    private int framePayloadType;

    private long streamDeviceId;
    private int streamChannel;

    public Jt1078ProtocolDecoder(Protocol protocol) {
        super(protocol);
    }

    @Inject
    public void setDeviceLookupService(DeviceLookupService deviceLookupService) {
        this.deviceLookupService = deviceLookupService;
    }

    @Inject
    public void setStreamManager(VideoStreamManager streamManager) {
        this.streamManager = streamManager;
    }

    @Override
    protected Object decode(
            Channel channel, SocketAddress remoteAddress, Object msg) throws Exception {

        ByteBuf buf = (ByteBuf) msg;

        buf.readUnsignedInt(); // header
        buf.readUnsignedByte(); // V/P/X/CC
        int payloadType = buf.readUnsignedByte() & 0x7F; // M/PT
        buf.readUnsignedShort(); // index

        int idLength = buf.getUnsignedShort(buf.readerIndex()) == 0 ? 10 : 6;
        String uniqueId = Jt808ProtocolDecoder.decodeId(buf.readSlice(idLength));
        int videoChannel = buf.readUnsignedByte();
        int rawType = buf.readUnsignedByte();
        int dataType = BitUtil.from(rawType, 4);
        int subpackageType = BitUtil.to(rawType, 4);
        long timestamp = buf.readLong();

        if (dataType <= 2) {
            buf.skipBytes(4); // i-frame interval + frame interval
        }

        int bodyLength = buf.readUnsignedShort();

        if (bodyLength == 0 || dataType > 2) {
            return null;
        }

        Device device = deviceLookupService.lookup(new String[]{uniqueId});
        if (device == null && uniqueId.length() >= 14) {
            // Device may encode IMEI with a different Luhn check digit - try all alternatives
            String prefix = uniqueId.substring(0, uniqueId.length() - 1);
            LOGGER.warn("JT1078 device lookup failed for uniqueId={}, trying alternate check digits", uniqueId);
            for (int d = 0; d <= 9; d++) {
                device = deviceLookupService.lookup(new String[]{prefix + d});
                if (device != null) {
                    LOGGER.info("JT1078 device matched with alternate uniqueId={}", prefix + d);
                    break;
                }
            }
        }
        if (device == null) {
            LOGGER.warn("JT1078 device not found for uniqueId={}", uniqueId);
            return null;
        }

        streamDeviceId = device.getId();
        streamChannel = videoChannel;

        ByteBuf body = buf.readRetainedSlice(bodyLength);

        if (subpackageType == 0) {
            boolean isKeyFrame = dataType == 0;
            streamManager.handleFrame(streamDeviceId, videoChannel, body, timestamp, isKeyFrame, payloadType);
            body.release();
        } else if (subpackageType == 1) {
            if (frameBuffer != null && frameBuffer.readableBytes() > 0) {
                boolean prevKeyFrame = frameDataType == 0;
                streamManager.handleFrame(
                        streamDeviceId, streamChannel, frameBuffer, frameTimestamp, prevKeyFrame, framePayloadType);
                frameBuffer.release();
            }
            frameBuffer = Unpooled.compositeBuffer();
            frameBuffer.addComponent(true, body);
            frameDataType = dataType;
            frameTimestamp = timestamp;
            framePayloadType = payloadType;
        } else if (subpackageType == 3) {
            if (frameBuffer != null) {
                frameBuffer.addComponent(true, body);
            } else {
                body.release();
            }
        } else if (subpackageType == 2) {
            if (frameBuffer != null) {
                frameBuffer.addComponent(true, body);
                boolean isKeyFrame = frameDataType == 0;
                streamManager.handleFrame(
                        streamDeviceId, videoChannel, frameBuffer, frameTimestamp, isKeyFrame, framePayloadType);
                frameBuffer.release();
                frameBuffer = null;
            } else {
                body.release();
            }
        } else {
            body.release();
        }

        return null;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            IdleStateEvent event = (IdleStateEvent) evt;
            if (event.state() == IdleState.READER_IDLE) {
                LOGGER.info("JT1078 channel idle timeout (20s) for device {}, closing dead socket", streamDeviceId);
                ctx.close();
            }
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        super.channelInactive(ctx);
        if (frameBuffer != null && frameBuffer.readableBytes() > 0 && streamDeviceId > 0 && streamManager != null) {
            boolean prevKeyFrame = frameDataType == 0;
            streamManager.handleFrame(
                    streamDeviceId, streamChannel, frameBuffer, frameTimestamp, prevKeyFrame, framePayloadType);
            frameBuffer.release();
            frameBuffer = null;
        }
        if (streamDeviceId > 0 && streamManager != null) {
            streamManager.finishPendingSegment(streamDeviceId, streamChannel);
        }
        if (frameBuffer != null) {
            frameBuffer.release();
            frameBuffer = null;
        }
    }

}
