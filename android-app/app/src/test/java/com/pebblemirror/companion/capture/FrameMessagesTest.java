package com.pebblemirror.companion.capture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.pebblemirror.companion.protocol.WatchProtocol;
import com.pebblemirror.companion.protocol.WatchValue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Verifies that a full emery keyframe fits in one 8K AppMessage and chunks safely. */
public class FrameMessagesTest {
    private static FrameEncoder.TileFrame frame(int tiles, boolean keyframe) {
        List<FrameEncoder.TileRecord> records = new ArrayList<>();
        for (int i = 0; i < tiles; i++) {
            records.add(new FrameEncoder.TileRecord(i, new byte[8]));
        }
        return new FrameEncoder.TileFrame(7, 200, 228, 206, 0, keyframe, records);
    }

    @Test
    public void fullFrameFitsOneEightKilobyteMessage() {
        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame(725, true), 8200);
        assertEquals(1, messages.size());
        Map<Integer, WatchValue> message = messages.get(0);
        assertEquals(0, WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_START, -1));
        assertEquals(725, WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_COUNT, -1));
        assertEquals(WatchProtocol.FRAME_FINAL | WatchProtocol.FRAME_KEYFRAME,
                WatchProtocol.intValue(message, WatchProtocol.KEY_FLAGS, -1));
        assertEquals(7250, message.get(WatchProtocol.KEY_DATA).bytes.length);
    }

    @Test
    public void smallInboxChunksInOrderWithFinalAndKeyframeBits() {
        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame(725, true), 3000);
        assertTrue(messages.size() > 1);
        int expectedStart = 0;
        int totalTiles = 0;
        for (int i = 0; i < messages.size(); i++) {
            Map<Integer, WatchValue> message = messages.get(i);
            int start = WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_START, -1);
            int count = WatchProtocol.intValue(message, WatchProtocol.KEY_TILE_COUNT, -1);
            int flags = WatchProtocol.intValue(message, WatchProtocol.KEY_FLAGS, -1);
            assertEquals(expectedStart, start);
            assertEquals(i == 0, (flags & WatchProtocol.FRAME_KEYFRAME) != 0);
            assertEquals(i == messages.size() - 1, (flags & WatchProtocol.FRAME_FINAL) != 0);
            expectedStart += count;
            totalTiles += count;
        }
        assertEquals(725, totalTiles);
    }

    @Test
    public void deltaFrameDoesNotSetKeyframeBit() {
        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame(3, false), 8200);
        assertEquals(1, messages.size());
        int flags = WatchProtocol.intValue(messages.get(0), WatchProtocol.KEY_FLAGS, -1);
        assertEquals(WatchProtocol.FRAME_FINAL, flags);
    }

    @Test
    public void colorUpdateMessageContainsOnlyChangedBlocks() {
        FrameEncoder.TileFrame frame = frame(0, true);
        frame.colorMode = true;
        frame.colorBlocksX = 13;
        frame.colorBlocksY = 15;
        frame.changedColorBlocks = new int[]{0, 7};
        frame.colorFg = new byte[]{(byte) 0xff, 0, 0, 0, 0, 0, 0, 0x0c};
        frame.colorBg = new byte[]{(byte) 0xc0, 0, 0, 0, 0, 0, 0, 0x30};

        Map<Integer, WatchValue> colors = WatchProtocol.colorUpdates(frame);
        assertEquals(WatchProtocol.KIND_COLOR,
                WatchProtocol.intValue(colors, WatchProtocol.KEY_KIND, -1));
        byte[] data = colors.get(WatchProtocol.KEY_DATA).bytes;
        assertEquals(8, data.length);
        assertEquals(0, data[0] & 0xff);
        assertEquals(0, data[1] & 0xff);
        assertEquals(0xff, data[2] & 0xff);
        assertEquals(0xc0, data[3] & 0xff);
        assertEquals(7, data[4] & 0xff);
        assertEquals(0, data[5] & 0xff);
        assertEquals(0x0c, data[6] & 0xff);
        assertEquals(0x30, data[7] & 0xff);

        frame.changedColorBlocks = new int[0];
        assertNull(WatchProtocol.colorUpdates(frame));
    }

    @Test
    public void deltaFrameChunkStartIsZeroEvenWhenFirstTileIsNotZero() {
        // A delta frame whose first changed tile is somewhere in the middle must
        // still report chunk offset 0: the watchapp treats a non-zero offset as
        // a lost first chunk and would request a fresh keyframe every frame.
        List<FrameEncoder.TileRecord> records = new ArrayList<>();
        records.add(new FrameEncoder.TileRecord(37, new byte[8]));
        records.add(new FrameEncoder.TileRecord(38, new byte[8]));
        FrameEncoder.TileFrame delta = new FrameEncoder.TileFrame(
                9, 200, 228, 206, 0, false, records);

        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(delta, 8200);
        assertEquals(1, messages.size());
        assertEquals(0, WatchProtocol.intValue(
                messages.get(0), WatchProtocol.KEY_TILE_START, -1));
        assertEquals(2, WatchProtocol.intValue(
                messages.get(0), WatchProtocol.KEY_TILE_COUNT, -1));
    }
}
