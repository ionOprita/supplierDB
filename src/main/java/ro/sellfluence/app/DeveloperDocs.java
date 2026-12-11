package ro.sellfluence.app;

import gg.jte.html.HtmlContent;
import org.commonmark.ext.footnotes.FootnotesExtension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.ext.heading.anchor.HeadingAnchorExtension;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Heading;
import org.commonmark.node.Link;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class DeveloperDocs {
    private static final URI DOC_DIRECTORY = URI.create("/doc/");
    static final String ROUTE = "/admin/docs";
    private static final String REPOSITORY_FILES = "https://github.com/ionOprita/supplierDB/blob/master";
    private static final String OVERVIEW = "Overview.md";
    private static final Pattern FILENAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*\\.md");
    private static final Parser PARSER = Parser.builder()
            .extensions(List.of(TablesExtension.create(), FootnotesExtension.create()))
            .build();
    private static final HtmlRenderer RENDERER = HtmlRenderer.builder()
            .extensions(List.of(TablesExtension.create(), FootnotesExtension.create(), HeadingAnchorExtension.create()))
            .escapeHtml(true)
            .sanitizeUrls(true)
            .build();

    private final Path directory;

    DeveloperDocs(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    public record Entry(String filename, String title) {}

    record Page(String title, boolean hasTitleHeading, HtmlContent article) {}

    List<Entry> list() throws IOException {
        checkDirectory();
        var entries = new ArrayList<Entry>();
        try (var files = Files.newDirectoryStream(directory, "*.md")) {
            for (Path file : files) {
                String filename = file.getFileName().toString();
                if (!validFilename(filename) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                    continue;
                }
                try (var reader = new BufferedReader(new InputStreamReader(open(file), UTF_8))) {
                    String heading = reader.readLine();
                    entries.add(new Entry(filename, OVERVIEW.equals(filename) ? "Overview" : title(filename, heading)));
                } catch (NoSuchFileException ignored) {
                    // The file was removed after the directory was listed.
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        entries.sort(Comparator.comparing((Entry entry) -> !OVERVIEW.equals(entry.filename()))
                .thenComparing(Entry::title, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Entry::filename));
        return entries;
    }

    Page read(String filename) throws IOException {
        if (!validFilename(filename)) {
            throw new NoSuchFileException(filename);
        }
        checkDirectory();
        String markdown;
        try (var file = open(directory.resolve(filename))) {
            markdown = new String(file.readAllBytes(), UTF_8);
        }
        var document = PARSER.parse(markdown);
        document.accept(new AbstractVisitor() {
            @Override
            public void visit(Link link) {
                link.setDestination(resolveLink(link.getDestination()));
                visitChildren(link);
            }
        });
        boolean hasTitleHeading = document.getFirstChild() instanceof Heading heading && heading.getLevel() == 1;
        String html = RENDERER.render(document);
        return new Page(title(filename, markdown.lines().findFirst().orElse(null)),
                hasTitleHeading, output -> output.writeContent(html));
    }

    private void checkDirectory() throws NoSuchFileException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(directory.toString());
        }
    }

    private static InputStream open(Path file) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(file.toString());
        }
        return Files.newInputStream(file, NOFOLLOW_LINKS);
    }

    private static boolean validFilename(String filename) {
        return FILENAME.matcher(filename).matches();
    }

    private static String title(String filename, String firstLine) {
        if (firstLine != null && firstLine.startsWith("# ")) {
            String heading = firstLine.substring(2).strip();
            if (!heading.isEmpty()) {
                return heading;
            }
        }
        return filename.substring(0, filename.length() - ".md".length());
    }

    private static String resolveLink(String destination) {
        URI link;
        try {
            link = new URI(destination);
        } catch (URISyntaxException e) {
            return "";
        }
        if (link.isAbsolute()) {
            return link.getHost() != null && ("https".equalsIgnoreCase(link.getScheme())
                    || "http".equalsIgnoreCase(link.getScheme())) ? link.toASCIIString() : "";
        }
        if (link.getRawAuthority() != null || link.getPath().startsWith("/")) {
            return "";
        }
        if (link.getPath().isEmpty()) {
            return link.toASCIIString();
        }
        URI resolved = DOC_DIRECTORY.resolve(link).normalize();
        if (resolved.getPath().startsWith(DOC_DIRECTORY.getPath())) {
            String filename = resolved.getPath().substring(DOC_DIRECTORY.getPath().length());
            return validFilename(filename) ? ROUTE + resolved.toASCIIString().substring("/doc".length()) : "";
        }
        return resolved.getPath().startsWith("/../") ? "" : REPOSITORY_FILES + resolved.toASCIIString();
    }
}
