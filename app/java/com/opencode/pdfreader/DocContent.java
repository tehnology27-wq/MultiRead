package com.opencode.pdfreader;

import android.graphics.Bitmap;

import java.util.ArrayList;
import java.util.List;

/**
 * Format independent document content. TXT, RTF, DOC and DOCX files are
 * parsed into this small model and then laid out into a PDF.
 */
final class DocContent {
    static final int ALIGN_LEFT = 0;
    static final int ALIGN_CENTER = 1;
    static final int ALIGN_RIGHT = 2;

    static final class Run {
        String text = "";
        boolean bold;
        boolean italic;
        boolean underline;
        boolean strike;
        /** Font size in points, 0 means inherit the paragraph/default size. */
        float size;
        boolean superscript;
        boolean subscript;
        boolean monospace;
        /** Inline picture, when this run is an image instead of text. */
        Bitmap image;
        float imageWidth;
        float imageHeight;
        /** Encode this image as JPEG in the PDF (large scanned pages). */
        boolean jpeg;
    }

    static final class Block {
        final List<Run> runs = new ArrayList<>();
        int align = ALIGN_LEFT;
        String marker;
        float indent;
        /**
         * Extra offset of the first line. A negative value produces a hanging
         * indent, as used by Word for ordinary paragraphs.
         */
        float firstLine;
        float spaceBefore = -1f;
        float spaceAfter = -1f;
        float lineSpacing = 1f;
        int heading;
        /** Preformatted text keeps all spaces and line breaks (plain text). */
        boolean preformatted;

        Run addRun() {
            Run run = new Run();
            runs.add(run);
            return run;
        }

        boolean isEmpty() {
            for (Run run : runs) {
                if (run.image != null) return false;
                if (run.text != null && !run.text.trim().isEmpty()) return false;
            }
            return true;
        }
    }

    static final class Table {
        final List<List<String>> rows = new ArrayList<>();
        boolean header;
        float indent;
        /** Spreadsheet sheet table (XLS/XLSX/CSV): one sheet per table. */
        boolean sheetTable;
        String sheetName;
    }

    final List<Object> blocks = new ArrayList<>();

    Block newBlock() {
        Block block = new Block();
        blocks.add(block);
        return block;
    }

    boolean isEmpty() {
        for (Object block : blocks) {
            if (block instanceof Table) {
                if (!((Table) block).rows.isEmpty()) return false;
            } else if (block instanceof Block) {
                if (!((Block) block).isEmpty()) return false;
            }
        }
        return true;
    }
}
