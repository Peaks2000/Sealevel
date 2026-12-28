package dev.sealevel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * Remembers which blocks of one chunk were flooded and what each one was before.
 * A cell is (y - minHeight) * 256 + z * 16 + x.
 */
final class ChunkRecord {
    private final List<String> palette = new ArrayList<>();
    private final char[][] sections; // 0 = untouched, otherwise palette index + 1
    private int size;

    ChunkRecord(int height) {
        sections = new char[(height + 15) >> 4][];
    }

    boolean isEmpty() {
        return size == 0;
    }

    /** The block data that was there before flooding, or null if we never flooded this cell. */
    String original(int cell) {
        char[] section = sections[cell >> 12];
        if (section == null || section[cell & 4095] == 0) return null;
        return palette.get(section[cell & 4095] - 1);
    }

    /** Keeps the oldest original if the cell is already recorded. */
    void remember(int cell, String blockData) {
        char[] section = sections[cell >> 12];
        if (section == null) section = sections[cell >> 12] = new char[4096];
        if (section[cell & 4095] != 0) return;
        int index = palette.indexOf(blockData);
        if (index < 0) {
            index = palette.size();
            palette.add(blockData);
        }
        section[cell & 4095] = (char) (index + 1);
        size++;
    }

    void forget(int cell) {
        char[] section = sections[cell >> 12];
        if (section != null && section[cell & 4095] != 0) {
            section[cell & 4095] = 0;
            size--;
        }
    }

    byte[] toBytes() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
                out.writeInt(palette.size());
                for (String entry : palette) out.writeUTF(entry);
                for (char[] section : sections) {
                    out.writeBoolean(section != null);
                    if (section != null) for (char value : section) out.writeChar(value);
                }
            }
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static ChunkRecord fromBytes(byte[] data, int height) {
        ChunkRecord record = new ChunkRecord(height);
        try (DataInputStream in = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)))) {
            for (int i = in.readInt(); i > 0; i--) record.palette.add(in.readUTF());
            for (int s = 0; s < record.sections.length; s++) {
                if (!in.readBoolean()) continue;
                char[] section = record.sections[s] = new char[4096];
                for (int i = 0; i < 4096; i++) {
                    if ((section[i] = in.readChar()) != 0) record.size++;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return record;
    }
}
