/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary;
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification;
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationFileAttachment;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * PDFs that embed files, built in code: audio, an executable, a nested PDF, a
 * Flate bomb. No binary fixture is committed.
 */
public final class EmbeddedFileFixtures {

    /** Bytes of one second of {@link #mp3(double)} audio: 128 kbit/s. */
    public static final int MP3_BYTES_PER_SECOND = 16_000;

    private EmbeddedFileFixtures() {
    }

    /** One file to embed. */
    public record File(String name, byte[] bytes, boolean flate) {
        public static File of(String name, byte[] bytes) {
            return new File(name, bytes, true);
        }
    }

    /**
     * A file attached on a page by an annotation whose top is {@code top} points
     * below the page's top.
     */
    public record Attached(int page, float top, File file) {
    }

    /**
     * A constant-bit-rate MPEG-1 Layer III stream of {@code seconds}: frame headers
     * for 128 kbit/s at 44.1 kHz, then silence. What {@code MimeValidator} and the
     * duration parser read; not meant to play well.
     */
    public static byte[] mp3(double seconds) {
        int total = (int) Math.round(seconds * MP3_BYTES_PER_SECOND);
        byte[] bytes = new byte[total];
        for (int frame = 0; frame + 4 <= total; frame += 417) {
            bytes[frame] = (byte) 0xFF;
            bytes[frame + 1] = (byte) 0xFB;
            bytes[frame + 2] = (byte) 0x90;
            bytes[frame + 3] = 0;
        }
        return bytes;
    }

    /**
     * A Windows executable's first bytes, then a second of {@link #mp3(double)}
     * frames: an MP3 parser handed these bytes would find a duration, so only the
     * type check by signature keeps it out.
     */
    public static byte[] exe() {
        byte[] frames = mp3(1);
        byte[] bytes = new byte[64 + frames.length];
        bytes[0] = 'M';
        bytes[1] = 'Z';
        bytes[2] = (byte) 0x90;
        for (int i = 3; i < 64; i++) {
            bytes[i] = (byte) (i * 31);
        }
        System.arraycopy(frames, 0, bytes, 64, frames.length);
        return bytes;
    }

    /**
     * A PDF of {@code pages} pages of text, each page's text naming its page, with
     * the given attachments and name-tree files.
     */
    public static byte[] pdf(int pages, List<Attached> attached, List<File> nameTree) {
        try (PDDocument document = new PDDocument()) {
            var resources = new PDResources();
            resources.put(COSName.getPDFName("F1"), new PDType1Font(Standard14Fonts.FontName.HELVETICA));
            for (int p = 1; p <= pages; p++) {
                var page = new PDPage(PDRectangle.LETTER);
                page.setResources(resources);
                String content = "BT /F1 12 Tf 72 700 Td (Text on page " + p + " before the file) Tj ET\n"
                        + "BT /F1 12 Tf 72 200 Td (Text on page " + p + " after the file) Tj ET\n";
                page.setContents(new PDStream(document, new ByteArrayInputStream(content.getBytes(StandardCharsets.US_ASCII)),
                        COSName.FLATE_DECODE));
                document.addPage(page);
            }
            for (Attached a : attached) {
                var annotation = new PDAnnotationFileAttachment();
                annotation.setFile(spec(document, a.file()));
                annotation.setRectangle(new PDRectangle(72, 792 - a.top() - 20, 20, 20));
                document.getPage(a.page() - 1).getAnnotations().add(annotation);
            }
            if (!nameTree.isEmpty()) {
                Map<String, PDComplexFileSpecification> names = new LinkedHashMap<>();
                int n = 0;
                for (File file : nameTree) {
                    names.put(String.format("%02d-%s", ++n, file.name()), spec(document, file));
                }
                var tree = new PDEmbeddedFilesNameTreeNode();
                tree.setNames(names);
                var dictionary = new PDDocumentNameDictionary(document.getDocumentCatalog());
                dictionary.setEmbeddedFiles(tree);
                document.getDocumentCatalog().setNames(dictionary);
            }
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A one-page PDF attaching on page 1 an MP3 header followed by {@code zeros}
     * zero bytes, Flate-compressed: a few kilobytes in the file, {@code zeros}
     * bytes once inflated.
     */
    public static byte[] audioFlateBomb(long zeros) {
        try (PDDocument document = new PDDocument()) {
            var page = new PDPage(PDRectangle.LETTER);
            document.addPage(page);
            COSStream stream = document.getDocument().createCOSStream();
            stream.setItem(COSName.FILTER, COSName.FLATE_DECODE);
            stream.setItem(COSName.TYPE, COSName.EMBEDDED_FILE);
            try (OutputStream raw = stream.createRawOutputStream();
                    var zip = new DeflaterOutputStream(raw, new Deflater(Deflater.BEST_COMPRESSION), 64 * 1024)) {
                zip.write(mp3(1));
                byte[] block = new byte[64 * 1024];
                for (long left = zeros; left > 0; left -= block.length) {
                    zip.write(block, 0, (int) Math.min(block.length, left));
                }
            }
            var file = new PDEmbeddedFile(stream);
            var spec = new PDComplexFileSpecification();
            spec.setFile("bomb.mp3");
            spec.setFileUnicode("bomb.mp3");
            spec.setEmbeddedFile(file);
            var annotation = new PDAnnotationFileAttachment();
            annotation.setFile(spec);
            annotation.setRectangle(new PDRectangle(72, 500, 20, 20));
            page.getAnnotations().add(annotation);
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A one-page PDF attaching {@code bad.mp3}, whose Flate stream is cut short
     * (or, with {@code corrupt}, damaged in the middle), and then {@code good.mp3}
     * (2 s), both on page 1.
     */
    public static byte[] audioFlateDamaged(boolean corrupt) {
        try (PDDocument document = new PDDocument()) {
            var resources = new PDResources();
            resources.put(COSName.getPDFName("F1"), new PDType1Font(Standard14Fonts.FontName.HELVETICA));
            var page = new PDPage(PDRectangle.LETTER);
            page.setResources(resources);
            page.setContents(new PDStream(document,
                    new ByteArrayInputStream("BT /F1 12 Tf 72 700 Td (Text before the files) Tj ET\n".getBytes(StandardCharsets.US_ASCII)),
                    COSName.FLATE_DECODE));
            document.addPage(page);
            var packed = new ByteArrayOutputStream();
            try (var zip = new DeflaterOutputStream(packed)) {
                // Not constant: a stream that compresses to something worth cutting.
                byte[] clip = mp3(5);
                for (int i = 100; i < clip.length; i++) {
                    clip[i] = (byte) (i * 31 + (i >> 7));
                }
                zip.write(clip);
            }
            byte[] raw = packed.toByteArray();
            if (corrupt) {
                for (int i = raw.length / 3; i < raw.length / 3 + 40; i++) {
                    raw[i] = (byte) 0xFF;
                }
            } else {
                raw = Arrays.copyOf(raw, raw.length / 2);
            }
            COSStream stream = document.getDocument().createCOSStream();
            stream.setItem(COSName.FILTER, COSName.FLATE_DECODE);
            stream.setItem(COSName.TYPE, COSName.EMBEDDED_FILE);
            try (OutputStream out = stream.createRawOutputStream()) {
                out.write(raw);
            }
            var bad = new PDComplexFileSpecification();
            bad.setFile("bad.mp3");
            bad.setFileUnicode("bad.mp3");
            bad.setEmbeddedFile(new PDEmbeddedFile(stream));
            var first = new PDAnnotationFileAttachment();
            first.setFile(bad);
            first.setRectangle(new PDRectangle(72, 600, 20, 20));
            page.getAnnotations().add(first);
            var second = new PDAnnotationFileAttachment();
            second.setFile(spec(document, File.of("good.mp3", mp3(2))));
            second.setRectangle(new PDRectangle(72, 400, 20, 20));
            page.getAnnotations().add(second);
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A one-page PDF whose name tree lists one embedded file stream under two
     * names.
     */
    public static byte[] pdfWithFileListedTwice(File file) {
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage(PDRectangle.LETTER));
            PDComplexFileSpecification spec = spec(document, file);
            Map<String, PDComplexFileSpecification> names = new LinkedHashMap<>();
            names.put("01-" + file.name(), spec);
            names.put("02-copy-of-" + file.name(), spec);
            var tree = new PDEmbeddedFilesNameTreeNode();
            tree.setNames(names);
            var dictionary = new PDDocumentNameDictionary(document.getDocumentCatalog());
            dictionary.setEmbeddedFiles(tree);
            document.getDocumentCatalog().setNames(dictionary);
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static PDComplexFileSpecification spec(PDDocument document, File file) throws IOException {
        var embedded = new PDEmbeddedFile(document, new ByteArrayInputStream(file.bytes()), file.flate() ? COSName.FLATE_DECODE : null);
        embedded.setSize(file.bytes().length);
        // A declared subtype the extractor must ignore: the bytes decide.
        embedded.setSubtype(file.name().endsWith(".mp3") ? "audio/mpeg" : "application/octet-stream");
        var spec = new PDComplexFileSpecification();
        spec.setFile(file.name());
        spec.setFileUnicode(file.name());
        spec.setEmbeddedFile(embedded);
        spec.setEmbeddedFileUnicode(embedded);
        return spec;
    }
}
