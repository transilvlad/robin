package com.mimecast.robin.mime.parts;

import com.mimecast.robin.config.assertion.MimeConfig;
import com.mimecast.robin.mime.headers.MimeHeader;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.util.Magic;
import com.mimecast.robin.util.PathUtils;
import com.openhtmltopdf.extend.FSUriResolver;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import com.openhtmltopdf.swing.NaiveUserAgent;
import com.openhtmltopdf.util.XRLog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.regex.Pattern;

/**
 * MIME part container from pdf config.
 */
public class PdfMimePart extends MimePart {

    /**
     * What the text may load: remote and inline content, never a file of this host.
     */
    private static final Pattern REMOTE = Pattern.compile("^(https?|data):", Pattern.CASE_INSENSITIVE);

    /**
     * MimeConfig instance.
     */
    protected final MimeConfig config;

    /**
     * messageEnvelope instance.
     */
    protected final MessageEnvelope envelope;

    /**
     * URI of the local image the case names with {@code image} or {@code folder}, if any.
     */
    private String image;

    /**
     * Constructs a new FileMimePart instance with given BasicConfig instance.
     *
     * @param config   MimeConfig instance.
     * @param envelope MessageEnvelope instance.
     * @throws IOException Unable to open/read from file.
     */
    public PdfMimePart(MimeConfig config, MessageEnvelope envelope) throws IOException {
        this.config = config;
        config.getHeaders().forEach(h -> headers.put(h)); // Add headers.

        this.envelope = envelope;
        build();
    }

    /**
     * Builds PDF.
     *
     * @throws IOException Unable to open/read from file.
     */
    protected void build() throws IOException {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            XRLog.listRegisteredLoggers().forEach(logger -> {
                if (logger.contains("com.openhtmltopdf")) XRLog.setLevel(logger, Level.WARNING);
            });

            // The text is HTML and may come with a case from the API, which may name local files
            // only under its caseFilesPath: no file is read for it but the image the case names.
            FSUriResolver resolver = new NaiveUserAgent.DefaultUriResolver();
            new PdfRendererBuilder()
                    .useUriResolver((baseUri, uri) -> {
                        if (uri != null && uri.equals(image)) {
                            return uri;
                        }
                        String resolved = resolver.resolveURI(baseUri, uri);
                        return resolved != null && REMOTE.matcher(resolved).lookingAt() ? resolved : null;
                    })
                    .withHtmlContent(html(), System.getProperty("user.dir"))
                    .toStream(baos)
                    .run();

            body = new ByteArrayInputStream(baos.toByteArray());
        }
    }

    /**
     * Builds HTML.
     *
     * @return String.
     * @throws IOException Unable to open/read from file.
     */
    protected String html() throws IOException {
        StringBuilder html = new StringBuilder()
                .append("<html>")
                .append("<head>")
                .append("<style>")
                .append("body {padding: 40px;}")
                .append("</style>")
                .append("</head>")
                .append("<body>");

        if (config.hasProperty("text")) {
            html.append("<p>");
            html.append(Magic.envelopeMagicReplace(config.getStringProperty("text"), envelope));
            html.append("</p>");
        }

        String path = null;
        if (config.hasProperty("folder")) {
            path = PathUtils.folderFile(config.getStringProperty("folder"), Arrays.asList("jpg", "jpeg", "png", "gif"));
        } else if (config.hasProperty("image")) {
            path = Magic.envelopeMagicReplace(config.getStringProperty("image"), envelope);
        }
        if (path != null) {
            // As a URI, so the path is read the same on every system.
            image = Paths.get(System.getProperty("user.dir"), path).toUri().toString();
            html.append("<p><img src=\"").append(image).append("\"/></p>");
        }

        html.append("</body>")
                .append("</html>");

        return html.toString();
    }

    /**
     * Writes email to given output stream.
     *
     * @param outputStream OutputStream instance.
     * @return Self.
     * @throws IOException Unable to open/read from file or write to output stream.
     */
    @Override
    public MimePart writeTo(OutputStream outputStream) throws IOException {
        // Ensure we have a Content-Type header.
        MimeHeader contentType = getHeader("Content-Type");
        if (contentType == null) {
            headers.put(new MimeHeader("Content-Type", "application/pdf"));
        }

        super.writeTo(outputStream);

        return this;
    }
}
