package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads legacy PowerPoint 97-2003 (.ppt/.pps) binary files: text records
 * from the OLE "PowerPoint Document" stream (in slide order) and pictures
 * embedded in the "Pictures" stream.
 */
final class PptParser {
    private static final int RT_SLIDE = 0x03EE;
    private static final int RT_SLIDE_PERSIST_ATOM = 0x03F3;
    private static final int RT_SLIDE_LIST_WITH_TEXT = 0x0FF0;
    private static final int RT_TEXT_HEADER_ATOM = 0x0F9F;
    private static final int RT_TEXT_CHARS_ATOM = 0x0FA0;
    private static final int RT_TEXT_BYTES_ATOM = 0x0FA8;

    private static final int BLIP_EMF = 0xF01A;
    private static final int BLIP_WMF = 0xF01B;
    private static final int BLIP_JPEG = 0xF01D;
    private static final int BLIP_PNG = 0xF01E;
    private static final int BLIP_DIB = 0xF01F;
    private static final int BLIP_TIFF = 0xF029;

    private static final int MAX_DEPTH = 64;
    private static final int MAX_IMAGES = 60;
    private static final long MAX_IMAGE_PIXELS = 40L * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;
    private static final Charset CP1251 = Charset.forName("windows-1251");

    private static final class TextAtom {
        final String text;
        final int header;

        TextAtom(String text, int header) {
            this.text = text;
            this.header = header;
        }
    }

    private PptParser() {
    }

    static boolean hasPowerPointStream(File file) {
        OleFile ole = null;
        try {
            ole = new OleFile(file);
            return ole.hasStream("PowerPoint Document");
        } catch (Throwable t) {
            return false;
        } finally {
            if (ole != null) {
                try {
                    ole.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static DocContent parse(File file) throws IOException {
        OleFile ole = new OleFile(file);
        try {
            byte[] doc = ole.read("PowerPoint Document");
            if (doc == null || doc.length < 8) {
                throw new IOException("Not a PowerPoint presentation");
            }
            List<List<TextAtom>> slwtSlides = new ArrayList<>();
            findSlideList(doc, 0, doc.length, 0, slwtSlides);
            List<List<TextAtom>> slideRecords = new ArrayList<>();
            findSlideContainers(doc, 0, doc.length, 0, slideRecords);

            DocContent content = new DocContent();
            boolean slwtHasText = false;
            for (List<TextAtom> slide : slwtSlides) {
                if (!slide.isEmpty()) {
                    slwtHasText = true;
                    break;
                }
            }
            int count = Math.max(slwtSlides.size(), slideRecords.size());
            for (int i = 0; i < count; i++) {
                List<TextAtom> atoms = null;
                if (i < slwtSlides.size() && !slwtSlides.get(i).isEmpty()) {
                    atoms = slwtSlides.get(i);
                } else if (!slwtHasText && i < slideRecords.size()) {
                    atoms = slideRecords.get(i);
                }
                if (atoms != null) appendSlideText(content, atoms);
            }

            try {
                byte[] pictures = ole.read("Pictures");
                if (pictures != null) appendPictures(content, pictures);
            } catch (Throwable ignored) {
            }
            return content;
        } finally {
            ole.close();
        }
    }

    // ------------------------------------------------------------ record walk

    private static void findSlideList(byte[] data, int start, int end, int depth,
                                      List<List<TextAtom>> out) {
        if (depth > MAX_DEPTH) return;
        int pos = start;
        while (pos + 8 <= end) {
            int vi = u16(data, pos);
            int type = u16(data, pos + 2);
            long len = u32(data, pos + 4);
            if (len < 0 || pos + 8L + len > end) break;
            int bodyStart = pos + 8;
            int bodyEnd = bodyStart + (int) len;
            int ver = vi & 0x0F;
            int inst = vi >>> 4;
            if (type == RT_SLIDE_LIST_WITH_TEXT && inst == 0) {
                if (readSlideList(data, bodyStart, bodyEnd, out)) return;
            } else if (ver == 0x0F) {
                findSlideList(data, bodyStart, bodyEnd, depth + 1, out);
            }
            pos = bodyEnd;
        }
    }

    private static boolean readSlideList(byte[] data, int start, int end,
                                         List<List<TextAtom>> out) {
        int pos = start;
        List<TextAtom> current = null;
        int header = 1;
        while (pos + 8 <= end) {
            int type = u16(data, pos + 2);
            long len = u32(data, pos + 4);
            if (len < 0 || pos + 8L + len > end) break;
            int bodyStart = pos + 8;
            int bodyEnd = bodyStart + (int) len;
            if (type == RT_SLIDE_PERSIST_ATOM) {
                current = new ArrayList<>();
                out.add(current);
            } else if (type == RT_TEXT_HEADER_ATOM && len >= 4) {
                header = (int) u32(data, bodyStart);
            } else if (type == RT_TEXT_CHARS_ATOM) {
                if (current == null) {
                    current = new ArrayList<>();
                    out.add(current);
                }
                current.add(new TextAtom(decodeUtf16(data, bodyStart, bodyEnd), header));
            } else if (type == RT_TEXT_BYTES_ATOM) {
                if (current == null) {
                    current = new ArrayList<>();
                    out.add(current);
                }
                current.add(new TextAtom(decodeBytes(data, bodyStart, bodyEnd), header));
            }
            pos = bodyEnd;
        }
        return !out.isEmpty();
    }

    private static void findSlideContainers(byte[] data, int start, int end, int depth,
                                            List<List<TextAtom>> out) {
        if (depth > MAX_DEPTH) return;
        int pos = start;
        while (pos + 8 <= end) {
            int vi = u16(data, pos);
            int type = u16(data, pos + 2);
            long len = u32(data, pos + 4);
            if (len < 0 || pos + 8L + len > end) break;
            int bodyStart = pos + 8;
            int bodyEnd = bodyStart + (int) len;
            int ver = vi & 0x0F;
            if (type == RT_SLIDE && ver == 0x0F) {
                List<TextAtom> atoms = new ArrayList<>();
                collectTexts(data, bodyStart, bodyEnd, 0, new int[]{1}, atoms);
                out.add(atoms);
            } else if (ver == 0x0F) {
                findSlideContainers(data, bodyStart, bodyEnd, depth + 1, out);
            }
            pos = bodyEnd;
        }
    }

    private static void collectTexts(byte[] data, int start, int end, int depth,
                                     int[] header, List<TextAtom> out) {
        if (depth > MAX_DEPTH) return;
        int pos = start;
        while (pos + 8 <= end) {
            int vi = u16(data, pos);
            int type = u16(data, pos + 2);
            long len = u32(data, pos + 4);
            if (len < 0 || pos + 8L + len > end) break;
            int bodyStart = pos + 8;
            int bodyEnd = bodyStart + (int) len;
            int ver = vi & 0x0F;
            if (type == RT_TEXT_HEADER_ATOM && len >= 4) {
                header[0] = (int) u32(data, bodyStart);
            } else if (type == RT_TEXT_CHARS_ATOM) {
                out.add(new TextAtom(decodeUtf16(data, bodyStart, bodyEnd), header[0]));
            } else if (type == RT_TEXT_BYTES_ATOM) {
                out.add(new TextAtom(decodeBytes(data, bodyStart, bodyEnd), header[0]));
            } else if (ver == 0x0F) {
                collectTexts(data, bodyStart, bodyEnd, depth + 1, header, out);
            }
            pos = bodyEnd;
        }
    }

    // ---------------------------------------------------------------- content

    private static void appendSlideText(DocContent content, List<TextAtom> atoms) {
        for (TextAtom atom : atoms) {
            if (atom == null || atom.text == null || atom.text.isEmpty()) continue;
            // Notes text is not part of the slide itself.
            if (atom.header == 2) continue;
            String text = atom.text.replace('\u000b', '\n').replace("\u0000", "");
            boolean title = atom.header == 0 || atom.header == 6;
            String[] paragraphs = text.split("\r", -1);
            for (String para : paragraphs) {
                if (para.trim().isEmpty()) continue;
                String value = title ? para.trim() : para.replaceAll("[ \\t]+$", "");
                if (value.trim().isEmpty()) continue;
                DocContent.Block block = content.newBlock();
                if (title) {
                    block.heading = 1;
                } else {
                    block.spaceBefore = 3f;
                    block.spaceAfter = 3f;
                    block.lineSpacing = 1.05f;
                }
                DocContent.Run run = block.addRun();
                run.text = value;
            }
        }
    }

    private static void appendPictures(DocContent content, byte[] pictures) {
        int pos = 0;
        int added = 0;
        long pixels = 0;
        int len = pictures.length;
        while (pos + 8 <= len && added < MAX_IMAGES) {
            int type = u16(pictures, pos + 2);
            long recLen = u32(pictures, pos + 4);
            if (recLen < 8 || pos + 8L + recLen > len) break;
            int bodyStart = pos + 8;
            int bodyEnd = bodyStart + (int) recLen;
            if (type == BLIP_PNG || type == BLIP_JPEG || type == BLIP_EMF
                    || type == BLIP_WMF || type == BLIP_DIB || type == BLIP_TIFF) {
                byte[] image = extractBlip(pictures, bodyStart, bodyEnd);
                if (image != null) {
                    Bitmap bitmap = decodeImage(image, MAX_IMAGE_PIXELS - pixels);
                    if (bitmap != null) {
                        pixels += (long) bitmap.getWidth() * bitmap.getHeight();
                        DocContent.Block block = content.newBlock();
                        block.spaceBefore = 4f;
                        block.spaceAfter = 4f;
                        DocContent.Run run = block.addRun();
                        run.image = bitmap;
                        added++;
                    }
                }
            }
            pos = bodyEnd;
        }
    }

    private static byte[] extractBlip(byte[] data, int bodyStart, int bodyEnd) {
        int scanStart = bodyStart + 16;
        if (scanStart >= bodyEnd) return null;
        int scanEnd = Math.min(bodyEnd, scanStart + 64);
        int found = -1;
        int sigLen = 0;
        int png = indexOf(data, scanStart, scanEnd, new byte[]{
                (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        if (png >= 0) {
            found = png;
            sigLen = 8;
        }
        if (found < 0) {
            int jpg = indexOf(data, scanStart, scanEnd, new byte[]{
                    (byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
            if (jpg >= 0) {
                found = jpg;
                sigLen = 3;
            }
        }
        if (found < 0) {
            int gif = indexOf(data, scanStart, scanEnd, new byte[]{'G', 'I', 'F', '8'});
            if (gif >= 0) {
                found = gif;
                sigLen = 4;
            }
        }
        if (found < 0 || sigLen == 0) return null;
        int size = bodyEnd - found;
        if (size <= sigLen || size > MAX_IMAGE_BYTES) return null;
        byte[] out = new byte[size];
        System.arraycopy(data, found, out, 0, size);
        return out;
    }

    private static int indexOf(byte[] data, int from, int to, byte[] pattern) {
        int max = to - pattern.length;
        for (int i = from; i <= max; i++) {
            boolean match = true;
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    match = false;
                    break;
                }
            }
            if (match) return i;
        }
        return -1;
    }

    private static Bitmap decodeImage(byte[] data, long pixelBudget) {
        if (pixelBudget <= 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 1400
                    || bounds.outHeight / (sample * 2) >= 1400) {
                sample *= 2;
            }
            long pixels = (long) (bounds.outWidth / sample)
                    * (long) (bounds.outHeight / sample);
            if (pixels > pixelBudget) return null;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(data, 0, data.length, options);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String decodeUtf16(byte[] data, int start, int end) {
        if (end <= start) return "";
        String value = new String(data, start, end - start, StandardCharsets.UTF_16LE);
        return stripNulls(value);
    }

    private static String decodeBytes(byte[] data, int start, int end) {
        if (end <= start) return "";
        String value = new String(data, start, end - start, CP1251);
        return stripNulls(value);
    }

    private static String stripNulls(String value) {
        int n = value.length();
        while (n > 0 && value.charAt(n - 1) == '\u0000') n--;
        return n == value.length() ? value : value.substring(0, n);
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
}
