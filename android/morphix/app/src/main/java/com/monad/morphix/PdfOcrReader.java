package com.monad.morphix;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.ExecutionException;

final class PdfOcrReader {
    private static final int MAX_RENDER_DIMENSION = 3000;
    private static final float MAX_RENDER_SCALE = 2.0f;

    private PdfOcrReader() {}

    static String read(byte[] bytes) throws IOException {
        StringBuilder text = new StringBuilder();
        for (String page : readPages(bytes)) {
            if (page.isEmpty()) continue;
            if (text.length() > 0) text.append("\n\n");
            text.append(page);
        }
        return text.toString();
    }

    static java.util.List<String> readPages(byte[] bytes) throws IOException {
        File temporaryPdf = null;
        ParcelFileDescriptor descriptor = null;
        PdfRenderer renderer = null;
        TextRecognizer recognizer = null;
        try {
            temporaryPdf = File.createTempFile("morphix-pdf-", ".pdf");
            try (FileOutputStream fileOutput = new FileOutputStream(temporaryPdf)) {
                fileOutput.write(bytes);
            }
            try (PDDocument document = PDDocument.load(
                    temporaryPdf, MemoryUsageSetting.setupTempFileOnly())) {
                java.util.List<String> pages = new java.util.ArrayList<>();
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setSortByPosition(true);
                stripper.setPageEnd("");

                for (int pageIndex = 0; pageIndex < document.getNumberOfPages(); pageIndex++) {
                    stripper.setStartPage(pageIndex + 1);
                    stripper.setEndPage(pageIndex + 1);
                    String pageText = stripper.getText(document).trim();
                    if (pageText.isEmpty()) {
                        if (renderer == null) {
                            descriptor = ParcelFileDescriptor.open(
                                    temporaryPdf, ParcelFileDescriptor.MODE_READ_ONLY);
                            renderer = new PdfRenderer(descriptor);
                        }
                        if (recognizer == null) {
                            recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
                        }
                        pageText = recognizePage(renderer, recognizer, pageIndex);
                    }
                    pages.add(pageText);
                }
                boolean hasText = false;
                for (String page : pages) hasText |= !page.isEmpty();
                if (!hasText) {
                    throw new IOException("No readable text was found in the PDF, including by OCR.");
                }
                return pages;
            }
        } catch (InvalidPasswordException error) {
            throw new IOException("Password-protected PDFs cannot be converted.", error);
        } finally {
            if (recognizer != null) recognizer.close();
            if (renderer != null) renderer.close();
            if (descriptor != null) descriptor.close();
            if (temporaryPdf != null && !temporaryPdf.delete()) temporaryPdf.deleteOnExit();
        }
    }

    private static String recognizePage(PdfRenderer renderer, TextRecognizer recognizer, int pageIndex)
            throws IOException {
        PdfRenderer.Page page = renderer.openPage(pageIndex);
        Bitmap bitmap = null;
        try {
            float scale = Math.min(MAX_RENDER_SCALE, Math.min(
                    (float) MAX_RENDER_DIMENSION / page.getWidth(),
                    (float) MAX_RENDER_DIMENSION / page.getHeight()));
            int width = Math.max(1, Math.round(page.getWidth() * scale));
            int height = Math.max(1, Math.round(page.getHeight() * scale));
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Matrix transform = new Matrix();
            transform.setScale(scale, scale);
            page.render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            try {
                return Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0))).getText().trim();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("OCR was interrupted on PDF page " + (pageIndex + 1) + ".", error);
            } catch (ExecutionException error) {
                throw new IOException("OCR failed on PDF page " + (pageIndex + 1) + ": "
                        + error.getCause().getMessage(), error.getCause());
            }
        } finally {
            if (bitmap != null) bitmap.recycle();
            page.close();
        }
    }
}
