package com.opencode.pdfreader;

import android.content.Context;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

public final class PdfPrintAdapter extends PrintDocumentAdapter {
    private final Context context;
    private final File file;
    private final String jobName;
    private final int pageCount;

    public PdfPrintAdapter(Context context, File file, String jobName, int pageCount) {
        this.context = context.getApplicationContext();
        this.file = file;
        this.jobName = jobName;
        this.pageCount = Math.max(1, pageCount);
    }

    @Override
    public void onLayout(PrintAttributes oldAttributes, PrintAttributes newAttributes,
                         CancellationSignal cancellationSignal, LayoutResultCallback callback,
                         Bundle extras) {
        if (cancellationSignal != null && cancellationSignal.isCanceled()) {
            callback.onLayoutCancelled();
            return;
        }
        PrintDocumentInfo info = new PrintDocumentInfo.Builder(jobName)
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(pageCount)
                .build();
        callback.onLayoutFinished(info, !newAttributes.equals(oldAttributes));
    }

    @Override
    public void onWrite(PageRange[] pages, ParcelFileDescriptor destination,
                        CancellationSignal cancellationSignal, WriteResultCallback callback) {
        if (cancellationSignal != null && cancellationSignal.isCanceled()) {
            callback.onWriteCancelled();
            return;
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(destination.getFileDescriptor());
            Utils.copyFile(file, out);
            callback.onWriteFinished(new PageRange[]{new PageRange(0, pageCount - 1)});
        } catch (IOException e) {
            callback.onWriteFailed(e.getMessage());
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    @Override
    public void onFinish() {
        super.onFinish();
    }
}
