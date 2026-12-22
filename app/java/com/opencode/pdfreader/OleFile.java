package com.opencode.pdfreader;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal reader for OLE2 compound files, used by the Word 97-2003 parser.
 * Only stream extraction is implemented.
 */
final class OleFile implements Closeable {
    private static final int FREESECT = 0xFFFFFFFF;
    private static final int ENDOFCHAIN = 0xFFFFFFFE;
    private static final int MAX_FILE = 96 * 1024 * 1024;

    private static final class Entry {
        String name;
        int type;
        int start;
        long size;
    }

    private final byte[] data;
    private final int sectorSize;
    private final int miniSectorSize;
    private final int miniCutoff;
    private final int[] fat;
    private final int[] miniFat;
    private final Entry root;
    private final Map<String, Entry> entries = new HashMap<>();
    private byte[] miniStream;

    OleFile(File file) throws IOException {
        long length = file.length();
        if (length <= 0 || length > MAX_FILE) throw new IOException("Unsupported file size");
        data = new byte[(int) length];
        InputStream in = new FileInputStream(file);
        try {
            int off = 0;
            while (off < data.length) {
                int read = in.read(data, off, data.length - off);
                if (read < 0) break;
                off += read;
            }
        } finally {
            in.close();
        }
        if (data.length < 512 || u32(0) != 0xE011CFD0L || u32(4) != 0xE11AB1A1L) {
            throw new IOException("Not an OLE document");
        }
        sectorSize = 1 << u16(0x1E);
        miniSectorSize = 1 << u16(0x20);
        if (sectorSize < 512 || sectorSize > 65536 || miniSectorSize < 16
                || miniSectorSize > 4096) {
            throw new IOException("Broken OLE header");
        }
        int fatSectors = (int) Math.min(u32(0x2C), data.length / sectorSize + 1);
        int firstDir = (int) u32(0x30);
        miniCutoff = (int) u32(0x38);
        int firstMiniFat = (int) u32(0x3C);
        int miniFatSectors = (int) Math.min(u32(0x40), data.length / sectorSize + 1);
        int firstDifat = (int) u32(0x44);
        int difatSectors = (int) Math.min(u32(0x48), data.length / sectorSize + 1);

        List<Integer> fatSectorList = new ArrayList<>();
        for (int i = 0; i < 109; i++) {
            int sector = (int) u32(0x4C + i * 4);
            if (sector != FREESECT && sector != ENDOFCHAIN) fatSectorList.add(sector);
        }
        int difat = firstDifat;
        for (int i = 0; i < difatSectors && difat != FREESECT && difat != ENDOFCHAIN; i++) {
            int offset = sectorOffset(difat);
            if (offset < 0 || offset + sectorSize > data.length) break;
            int perSector = sectorSize / 4 - 1;
            for (int j = 0; j < perSector; j++) {
                int sector = (int) u32(offset + j * 4);
                if (sector != FREESECT && sector != ENDOFCHAIN) fatSectorList.add(sector);
            }
            difat = (int) u32(offset + sectorSize - 4);
        }
        if (fatSectorList.size() > fatSectors) {
            fatSectorList = fatSectorList.subList(0, fatSectors);
        }

        fat = new int[fatSectorList.size() * (sectorSize / 4)];
        int fatIndex = 0;
        for (int sector : fatSectorList) {
            int offset = sectorOffset(sector);
            if (offset < 0 || offset + sectorSize > data.length) continue;
            for (int i = 0; i < sectorSize / 4; i++) {
                fat[fatIndex++] = (int) u32(offset + i * 4);
            }
        }

        Entry foundRoot = null;
        byte[] directory = readChain(firstDir, null, fat);
        for (int offset = 0; offset + 128 <= directory.length; offset += 128) {
            int nameLength = u16(directory, offset + 0x40);
            if (nameLength < 2 || nameLength > 64) continue;
            int type = directory[offset + 0x42] & 0xFF;
            if (type != 1 && type != 2 && type != 5) continue;
            String name = new String(directory, offset, nameLength - 2,
                    java.nio.charset.StandardCharsets.UTF_16LE);
            Entry entry = new Entry();
            entry.name = name;
            entry.type = type;
            entry.start = (int) u32(directory, offset + 0x74);
            entry.size = u64(directory, offset + 0x78);
            if (type == 5) {
                foundRoot = entry;
            } else if (type == 2) {
                entries.put(name, entry);
            }
        }
        if (foundRoot == null) throw new IOException("No OLE root entry");
        root = foundRoot;

        byte[] miniFatBytes = miniFatSectors > 0
                ? readChain(firstMiniFat, (long) miniFatSectors * sectorSize, fat)
                : new byte[0];
        miniFat = new int[miniFatBytes.length / 4];
        for (int i = 0; i < miniFat.length; i++) {
            miniFat[i] = (int) u32(miniFatBytes, i * 4);
        }
    }

    boolean hasStream(String name) {
        return entries.containsKey(name);
    }

    byte[] read(String name) throws IOException {
        Entry entry = entries.get(name);
        if (entry == null) return null;
        if (entry.size <= 0) return new byte[0];
        long size = Math.min(entry.size, MAX_FILE);
        if (entry.size < miniCutoff) {
            if (miniStream == null) {
                miniStream = readChain(root.start, root.size, fat);
            }
            int[] chain = miniFat;
            int pos = entry.start;
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream((int) size);
            int guard = 0;
            while (pos != ENDOFCHAIN && pos != FREESECT && guard++ < miniFat.length + 8) {
                int offset = pos * miniSectorSize;
                if (offset < 0 || offset >= miniStream.length) break;
                int length = Math.min(miniSectorSize, miniStream.length - offset);
                out.write(miniStream, offset, length);
                if (out.size() >= size) break;
                if (pos >= chain.length) break;
                pos = chain[pos];
            }
            return trim(out.toByteArray(), size);
        }
        byte[] result = readChain(entry.start, size, fat);
        return trim(result, size);
    }

    private static byte[] trim(byte[] bytes, long size) {
        if (bytes.length <= size) return bytes;
        byte[] out = new byte[(int) size];
        System.arraycopy(bytes, 0, out, 0, out.length);
        return out;
    }

    private byte[] readChain(int start, Long maxSize, int[] chain) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int pos = start;
        int guard = 0;
        boolean[] seen = new boolean[Math.max(chain.length, 1)];
        while (pos != ENDOFCHAIN && pos != FREESECT && pos >= 0
                && guard++ <= chain.length + 8) {
            if (pos < seen.length) {
                if (seen[pos]) break;
                seen[pos] = true;
            }
            int offset = sectorOffset(pos);
            if (offset < 0 || offset + sectorSize > data.length) break;
            out.write(data, offset, sectorSize);
            if (maxSize != null && out.size() >= maxSize) break;
            if (pos >= chain.length) break;
            pos = chain[pos];
        }
        byte[] bytes = out.toByteArray();
        if (maxSize != null) return trim(bytes, maxSize);
        return bytes;
    }

    private int sectorOffset(int sector) {
        long offset = (long) (sector + 1) * sectorSize;
        if (offset < 0 || offset >= data.length) return -1;
        return (int) offset;
    }

    private int u16(int offset) {
        return u16(data, offset);
    }

    private long u32(int offset) {
        return u32(data, offset);
    }

    private static int u16(byte[] b, int offset) {
        if (offset < 0 || offset + 2 > b.length) return 0;
        return (b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int offset) {
        if (offset < 0 || offset + 4 > b.length) return 0;
        return (b[offset] & 0xFFL) | ((b[offset + 1] & 0xFFL) << 8)
                | ((b[offset + 2] & 0xFFL) << 16) | ((b[offset + 3] & 0xFFL) << 24);
    }

    private static long u64(byte[] b, int offset) {
        long low = u32(b, offset);
        long high = u32(b, offset + 4);
        if (high == 0) return low;
        return low | (high << 32);
    }

    @Override
    public void close() {
        // Everything is in memory.
    }
}
