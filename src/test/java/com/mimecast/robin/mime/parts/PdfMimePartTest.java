package com.mimecast.robin.mime.parts;

import com.mimecast.robin.config.assertion.MimeConfig;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.util.StreamUtils;
import org.apache.commons.codec.binary.Base64;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PdfMimePartTest {

    @Test
    void writeTo() throws IOException {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();

        Map<String, Object> config = Stream.of(
                new AbstractMap.SimpleEntry<>("headers",
                        Arrays.asList(
                                Arrays.asList("Content-Type", "application/pdf; name=\"article.pdf\""),
                                Arrays.asList("Content-Disposition", "attachment; filename=\"article.pdf\""),
                                Arrays.asList("Content-Transfer-Encoding", "base64")
                        )
                ),
                new AbstractMap.SimpleEntry<>("folder", "src/test/resources/mime/")
        ).collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        new PdfMimePart(new MimeConfig(config), new MessageEnvelope()).writeTo(outputStream);

        Map<Integer, String> lines = StreamUtils.parseLines(outputStream);

        assertEquals("Content-Type: application/pdf; name=\"article.pdf\"\r\n", lines.get(1));
        assertEquals("Content-Disposition: attachment; filename=\"article.pdf\"\r\n", lines.get(2));
        assertEquals("Content-Transfer-Encoding: base64\r\n", lines.get(3));
        assertEquals("\r\n", lines.get(4));
        assertTrue(Base64.isBase64(lines.get(5)));
        assertTrue(Base64.isBase64(lines.get(6)));
    }

    @Test
    void onlyTheImageOrFolderOfTheCaseIsReadFromDisk() throws IOException {
        String image = "src/test/resources/mime/selfie.jpg";
        // The text is HTML, and would name any file Robin can read.
        Path absolute = Paths.get(System.getProperty("user.dir"), image);
        for (String src : List.of("file://" + absolute, absolute.toUri().toString(), image,
                "FILE:" + absolute.toUri().toString().substring(5), absolute.toString())) {
            assertEquals(0, images(Map.of("text", "<img src=\"" + src + "\"/>")), src);
        }
        assertEquals(1, images(Map.of("text", "<img src=\"" + image + "\"/>", "image", image)));
        assertEquals(1, images(Map.of("image", image)));
        assertEquals(1, images(Map.of("text", "<b>Selfie</b>", "folder", "src/test/resources/mime/")));
    }

    /**
     * Counts the images of the PDF a part is built as.
     */
    private static int images(Map<String, Object> config) throws IOException {
        int images = 0;
        try (PDDocument document = PDDocument.load(new PdfMimePart(new MimeConfig(config), new MessageEnvelope()).body)) {
            for (PDPage page : document.getPages()) {
                for (COSName name : page.getResources().getXObjectNames()) {
                    if (page.getResources().isImageXObject(name)) {
                        images++;
                    }
                }
            }
        }
        return images;
    }
}
