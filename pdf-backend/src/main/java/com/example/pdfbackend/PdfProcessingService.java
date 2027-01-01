package com.example.pdfbackend;

import org.apache.pdfbox.multipdf.LayerUtility;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.util.Matrix;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.image.*;
import org.apache.pdfbox.cos.*;
import java.awt.image.BufferedImage;
import java.io.IOException;

@Service
public class PdfProcessingService {

    // ==========================================
    // 1. PAGES PER SHEET & FOLDABLE LOGIC
    // ==========================================
    public byte[] generatePagesPerSheet(byte[] inputBytes, int pagesPerSheet, String paperSize, String mode) throws Exception {

        if (!Set.of(2,4,8,16).contains(pagesPerSheet) || !Set.of("standard","foldable").contains(mode))
            throw new IllegalArgumentException("Choose a supported layout and 2, 4, 8 or 16 pages per sheet.");
        PDRectangle outSize = switch (paperSize.toUpperCase(Locale.ROOT)) {
            case "A3" -> PDRectangle.A3;
            case "LETTER" -> PDRectangle.LETTER;
            case "LEGAL" -> PDRectangle.LEGAL;
            case "LANDSCAPE" -> new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth());
            case "PORTRAIT", "A4" -> PDRectangle.A4;
            default -> throw new IllegalArgumentException("Unsupported sheet size.");
        };

        boolean foldable = mode != null && mode.toLowerCase(Locale.ROOT).startsWith("fold");

        try (PDDocument src = openPdf(inputBytes);
             PDDocument dest = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            int srcCount = src.getNumberOfPages();
            LayerUtility layer = new LayerUtility(dest);

            int cols = columns(pagesPerSheet, outSize, foldable);
            int sides = (srcCount + pagesPerSheet - 1) / pagesPerSheet;
            if (foldable) sides += sides % 2;
            // Impose consecutive booklet pairs (last, first), then (second, penultimate).
            // Stack pairs down the sheet when printing more than one booklet spread.
            for (int side = 0; side < sides; side++) {
                PDPage page = new PDPage(outSize);
                dest.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(dest, page)) {
                    for (int j = 0; j < pagesPerSheet; j++) {
                        int index = side * pagesPerSheet + j;
                        if (foldable) {
                            int row = j / cols;
                            int col = j % cols;
                            int pair = row * (cols / 2) + (side % 2 == 0 ? col / 2 : (cols - 1 - col) / 2);
                            int low = (side / 2) * pagesPerSheet + 2 * pair + side % 2;
                            index = (col % 2 == side % 2) ? sides * pagesPerSheet - 1 - low : low;
                        }
                        if (index < srcCount) drawOne(layer, dest, src, cs, index, j, pagesPerSheet, cols, outSize);
                    }
                }
            }
            dest.save(out);
            return out.toByteArray();
        }
    }

    // ==========================================
    // 2. MERGE PDF (Robust Multi-file merge)
    // ==========================================
    public byte[] mergePdfs(MultipartFile[] files) throws Exception {
        List<PDDocument> srcDocs = new ArrayList<>();
        try (PDDocument dest = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (MultipartFile file : files) {
                if (file != null && !file.isEmpty()) {
                    PDDocument src = openPdf(file.getBytes());
                    srcDocs.add(src);
                    for (int i = 0; i < src.getNumberOfPages(); i++) {
                        copyPage(dest, src.getPage(i));
                    }
                }
            }
            dest.save(out);
            return out.toByteArray();
        } finally {
            for (PDDocument doc : srcDocs) {
                try {
                    doc.close();
                } catch (Exception ignored) {}
            }
        }
    }

    // ==========================================
    // 3. SPLIT / CUT PDF (Extracts requested page ranges)
    // ==========================================
    public byte[] splitPdf(byte[] inputBytes, String pagesStr) throws Exception {
        try (PDDocument src = openPdf(inputBytes);
             PDDocument dest = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            int total = src.getNumberOfPages();
            List<Integer> pagesToKeep = parsePageListOrRange(pagesStr, total);
            for (int p : pagesToKeep) {
                if (p >= 1 && p <= total) {
                    copyPage(dest, src.getPage(p - 1));
                }
            }
            dest.save(out);
            return out.toByteArray();
        }
    }

    // ==========================================
    // 4. COMPRESS PDF
    // ==========================================
    public byte[] compressPdf(byte[] inputBytes, String level) throws Exception {
        try (PDDocument doc = openPdf(inputBytes);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            float quality = switch (level) {
                case "low" -> 0.90f;
                case "medium", "recommended" -> 0.72f;
                case "high" -> 0.48f;
                default -> throw new IllegalArgumentException("Select a compression level.");
            };
            Set<COSDictionary> seen = new HashSet<>();
            for (PDPage page : doc.getPages()) compressImages(doc, page.getResources(), seen, quality);
            doc.save(out);
            return out.size() < inputBytes.length ? out.toByteArray() : inputBytes;
        }
    }

    // Keep text and vectors intact. Skip transparency, masks and non-RGB images.
    private void compressImages(PDDocument doc, PDResources resources, Set<COSDictionary> seen, float quality) throws IOException {
        if (resources == null || !seen.add(resources.getCOSObject())) return;
        for (COSName name : resources.getXObjectNames()) {
            var object = resources.getXObject(name);
            if (object instanceof PDFormXObject form) {
                compressImages(doc, form.getResources(), seen, quality);
            } else if (object instanceof PDImageXObject image) {
                var stream = image.getCOSObject();
                long pixels = (long)image.getWidth() * image.getHeight();
                if (pixels < 16384 || pixels > 16000000 || image.isStencil()
                        || stream.containsKey(COSName.MASK) || stream.containsKey(COSName.SMASK)
                        || !(image.getColorSpace() instanceof org.apache.pdfbox.pdmodel.graphics.color.PDDeviceRGB
                             || (image.getColorSpace() instanceof org.apache.pdfbox.pdmodel.graphics.color.PDICCBased icc && icc.getNumberOfComponents() == 3))) continue;
                BufferedImage decoded = image.getImage();
                PDImageXObject jpeg = JPEGFactory.createFromImage(doc, decoded, quality);
                if (jpeg.getCOSObject().getLength() < stream.getLength()) resources.put(name, jpeg);
            }
        }
    }

    // ==========================================
    // 5. DELETE PAGES (Deletes specified pages or ranges)
    // ==========================================
    public byte[] deletePages(byte[] inputBytes, String pagesStr) throws Exception {
        try (PDDocument src = openPdf(inputBytes);
             PDDocument dest = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            int totalPages = src.getNumberOfPages();
            Set<Integer> pagesToDelete = new HashSet<>(parsePageListOrRange(pagesStr, totalPages));

            if (pagesToDelete.size() == totalPages)
                throw new IllegalArgumentException("Keep at least one page.");
            for (int i = 1; i <= totalPages; i++) {
                if (!pagesToDelete.contains(i)) {
                    copyPage(dest, src.getPage(i - 1));
                }
            }

            dest.save(out);
            return out.toByteArray();
        }
    }

    // ==========================================
    // 6. REARRANGE PAGES (Sequences pages by custom order)
    // ==========================================
    public byte[] rearrangePages(byte[] inputBytes, String order) throws Exception {
        try (PDDocument src = openPdf(inputBytes);
             PDDocument dest = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            int total = src.getNumberOfPages();
            List<Integer> sequence = parsePageListOrRange(order, total, true);
            if (new HashSet<>(sequence).size() != total)
                throw new IllegalArgumentException("Include all " + total + " pages at least once. Use Extract to keep only a subset.");
            for (int number : sequence) copyPage(dest, src.getPage(number - 1));
            dest.save(out);
            return out.toByteArray();
        }
    }

    // ==========================================
    // 7. ADD PAGE NUMBERS (Fully Working)
    // ==========================================
    public byte[] addPageNumbers(byte[] inputBytes, String position, String margin, int startNumber, String format) throws Exception {
        try (PDDocument doc = openPdf(inputBytes);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            org.apache.pdfbox.pdmodel.font.PDFont font = org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA_BOLD;
            float fontSize = 12.0f;
            float marginOffset = margin.equals("tight") ? 15f : (margin.equals("wide") ? 50f : 30f);

            int totalPages = doc.getNumberOfPages();
            int currentNumber = startNumber;

            for (int i = 0; i < totalPages; i++) {
                PDPage page = doc.getPage(i);
                PDRectangle crop = page.getCropBox();
                int rotation = page.getRotation();
                PDRectangle mediaBox = rotation == 90 || rotation == 270
                    ? new PDRectangle(crop.getHeight(), crop.getWidth()) : crop;

                String text = String.valueOf(currentNumber);
                if (format.equals("pageX")) text = "Page " + currentNumber;
                if (format.equals("xOfY")) text = currentNumber + " of " + (startNumber + totalPages - 1);

                float textWidth = font.getStringWidth(text) / 1000 * fontSize;

                float x = mediaBox.getWidth() - marginOffset - textWidth; // Default to Right
                if (position.toLowerCase().contains("left")) {
                    x = marginOffset;
                } else if (position.toLowerCase().contains("center")) {
                    x = (mediaBox.getWidth() - textWidth) / 2f;
                }

                float y = marginOffset; // Default to Bottom
                if (position.toLowerCase().contains("top")) {
                    y = mediaBox.getHeight() - marginOffset - fontSize;
                }

                try (PDPageContentStream cs = new PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                    float x0 = crop.getLowerLeftX(), y0 = crop.getLowerLeftY();
                    float x1 = crop.getUpperRightX(), y1 = crop.getUpperRightY();
                    cs.transform(switch (rotation) {
                        case 90 -> new Matrix(0,1,-1,0,x1,y0);
                        case 180 -> new Matrix(-1,0,0,-1,x1,y1);
                        case 270 -> new Matrix(0,-1,1,0,x0,y1);
                        default -> Matrix.getTranslateInstance(x0,y0);
                    });
                    cs.beginText();
                    cs.setFont(font, fontSize);
                    cs.newLineAtOffset(x, y);
                    cs.showText(text);
                    cs.endText();
                }
                currentNumber++;
            }

            doc.save(out);
            return out.toByteArray();
        }
    }

    // ==========================================
    // HELPER METHODS
    // ==========================================
    private PDDocument openPdf(byte[] data) throws IOException {
        PDDocument pdf = PDDocument.load(data);
        if (pdf.getNumberOfPages() == 0 || pdf.isEncrypted()) {
            pdf.close();
            throw new IllegalArgumentException("Choose a non-empty, unlocked PDF.");
        }
        return pdf;
    }

    private void copyPage(PDDocument target, PDPage source) throws IOException {
        PDPage page = target.importPage(source);
        if (source.getResources() != null) page.setResources(source.getResources());
    }

    private List<Integer> parsePageListOrRange(String spec, int total) {
        return parsePageListOrRange(spec, total, false);
    }

    private List<Integer> parsePageListOrRange(String spec, int total, boolean repeats) {
        List<Integer> pages = new ArrayList<>();
        Set<Integer> used = new HashSet<>();
        if (spec == null || spec.isBlank()) throw new IllegalArgumentException("Enter page numbers.");
        for (String part : spec.split(",", -1)) {
            String[] ends = part.trim().split("\\s*-\\s*", -1);
            int start, end;
            try {
                if (ends.length > 2) throw new NumberFormatException();
                start = Integer.parseInt(ends[0]);
                end = ends.length == 2 ? Integer.parseInt(ends[1]) : start;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Use numbers or ranges like 1, 3-5.");
            }
            if (start < 1 || end < start || end > total)
                throw new IllegalArgumentException("Use ascending ranges between 1 and " + total + ".");
            for (int n = start; n <= end; n++) {
                if (pages.size() >= Math.max(1000L, 2L * total)) throw new IllegalArgumentException("Too many repeated pages.");
                pages.add(n);
                if (!repeats && !used.add(n)) throw new IllegalArgumentException("Page " + n + " appears more than once.");
            }
        }
        return pages;
    }

    private int columns(int count, PDRectangle sheet, boolean booklet) {
        boolean landscape = sheet.getWidth() > sheet.getHeight();
        return switch (count) {
            case 2 -> landscape || booklet ? 2 : 1;
            case 4 -> 2;
            case 8 -> landscape ? 4 : 2;
            default -> 4;
        };
    }

    private void drawOne(LayerUtility layer, PDDocument dest, PDDocument src, PDPageContentStream cs,
                         int srcPageIndex0, int positionIndex, int pagesPerSheet, int cols, PDRectangle outSize) throws Exception {

        if (srcPageIndex0 < 0 || srcPageIndex0 >= src.getNumberOfPages()) return;

        int rows = pagesPerSheet / cols;

        float cellW = outSize.getWidth() / cols;
        float cellH = outSize.getHeight() / rows;

        int row = positionIndex / cols;
        int col = positionIndex % cols;

        float cellX = col * cellW;
        float cellY = outSize.getHeight() - ((row + 1) * cellH);

        PDPage srcPage = src.getPage(srcPageIndex0);
        PDRectangle srcBox = (srcPage.getCropBox() != null) ? srcPage.getCropBox() : srcPage.getMediaBox();

        float srcW = srcBox.getWidth();
        float srcH = srcBox.getHeight();
        float scale = Math.min(cellW / srcW, cellH / srcH);

        float drawW = srcW * scale;
        float drawH = srcH * scale;

        float offsetX = cellX + (cellW - drawW) / 2f;
        float offsetY = cellY + (cellH - drawH) / 2f;

        PDFormXObject form = layer.importPageAsForm(src, srcPageIndex0);

        cs.saveGraphicsState();
        cs.transform(Matrix.getTranslateInstance(offsetX, offsetY));
        cs.transform(Matrix.getScaleInstance(scale, scale));
        cs.drawForm(form);
        cs.restoreGraphicsState();
    }
}
