package ro.sellfluence.googleapi;

import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpRequest;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DriveAPIFileLookupTest {
    private static final String NAME = "S. Stocuri";

    @Test void listsPaginatedReportSubfoldersAndOmitsTemplates() throws IOException {
        var drive = new MockDrive();
        String folder = "application/vnd.google-apps.folder";
        String sheet = "application/vnd.google-apps.spreadsheet";
        drive.page(Map.of("id", "root-id", "name", "Rapoarte", "mimeType", folder, "driveId", "shared"));
        drive.page(Map.of("files", List.of(Map.of("id", "model", "name", "Model", "mimeType", folder)),
                "nextPageToken", "page-2"));
        drive.page(Map.of("files", List.of(Map.of("id", "update", "name", "Update", "mimeType", folder))));
        drive.page(Map.of("files", List.of(Map.of("id", "book", "name", "9. Covoare", "mimeType", sheet,
                "modifiedTime", "2026-03-01T10:00:00Z"))));
        assertEquals(List.of(new DriveAPI.FolderSpreadsheet("book", "9. Covoare", "Rapoarte/Update",
                java.time.Instant.parse("2026-03-01T10:00:00Z"))),
                drive.api.listSpreadsheets("root-id", name -> !name.equals("Model")));
        assertEquals("/drive/v3/files/root-id", drive.requests.getFirst().getPath());
        assertTrue(parameter(drive.requests.get(1), "q").contains("'root-id' in parents"));
        assertEquals("shared", parameter(drive.requests.get(1), "driveId"));
        assertEquals("drive", parameter(drive.requests.get(1), "corpora"));
        assertEquals("page-2", parameter(drive.requests.get(2), "pageToken"));
        assertTrue(parameter(drive.requests.getLast(), "q").contains("'update' in parents"));
        assertEquals(4, drive.requests.size());
    }

    @Test void lookupCountsExactNonTrashedFilesAcrossTypesAndPages() throws IOException {
        String name = "O'Brien\\Stocuri";
        var drive = new MockDrive();
        drive.page(Map.of("nextPageToken", "p +/=", "files", List.of(
                Map.of("id", "wrong-case", "name", name.toLowerCase(java.util.Locale.ROOT)),
                Map.of("id", "in-trash", "name", name, "trashed", true))));
        drive.page(Map.of("files", List.of(
                Map.of("id", "folder", "name", name, "mimeType", "application/vnd.google-apps.folder"))));

        assertEquals("folder", drive.api.getFileId(name));
        assertEquals(2, drive.requests.size());
        for (URI request : drive.requests) {
            assertEquals("trashed = false and name = 'O\\'Brien\\\\Stocuri'", parameter(request, "q"));
            assertEquals("allDrives", parameter(request, "corpora"));
            assertEquals("true", parameter(request, "includeItemsFromAllDrives"));
            assertEquals("true", parameter(request, "supportsAllDrives"));
        }
        assertNull(parameter(drive.requests.getFirst(), "pageToken"));
        assertEquals("p +/=", parameter(drive.requests.getLast(), "pageToken"));
    }

    @Test void subsequentLookupDetectsANewDuplicateAndLaterDeletion() {
        var drive = new MockDrive();
        var api = drive.api;
        Map<String, Object> owned = Map.of("id", "existing", "name", NAME, "ownedByMe", true,
                "mimeType", "application/vnd.google-apps.spreadsheet");
        Map<String, Object> shared = Map.of("id", "later", "name", NAME, "ownedByMe", false,
                "mimeType", "application/pdf");
        drive.page(Map.of("files", List.of(owned)));
        assertEquals("existing", api.getFileId(NAME));
        assertEquals(NAME, api.getNameForId("existing"));

        drive.page(Map.of("files", List.of(owned), "nextPageToken", "next"));
        drive.page(Map.of("files", List.of(shared)));
        var conflict = assertThrows(IllegalArgumentException.class, () -> api.getFileId(NAME));
        assertTrue(conflict.getMessage().contains(NAME));

        drive.page(Map.of("files", List.of()));
        assertNull(api.getFileId(NAME));
        assertEquals(4, drive.requests.size());
    }

    @Test void repeatedFileIdAcrossPagesIsOneFile() throws IOException {
        var drive = new MockDrive();
        var match = Map.of("id", "one", "name", NAME);
        drive.page(Map.of("files", List.of(match), "nextPageToken", "second"));
        drive.page(Map.of("files", List.of(match)));
        assertEquals("one", drive.api.getFileId(NAME));
    }

    @Test void anIncompleteSearchCannotEstablishUniquenessOrAbsence() {
        for (var files : List.of(List.of(), List.of(Map.of("id", "one", "name", NAME)))) {
            var drive = new MockDrive();
            drive.page(Map.of("files", files, "incompleteSearch", true));
            var failure = assertThrows(IllegalArgumentException.class, () -> drive.api.getFileId(NAME));
            assertTrue(failure.getMessage().contains(NAME));
            assertTrue(failure.getMessage().contains("incomplete"));
        }
    }

    private static String parameter(URI request, String key) {
        return Arrays.stream(request.getRawQuery().split("&"))
                .filter(part -> part.startsWith(key + "="))
                .map(part -> URLDecoder.decode(part.substring(key.length() + 1), StandardCharsets.UTF_8))
                .findFirst().orElse(null);
    }

    private static final class MockDrive extends MockHttpTransport {
        final DriveAPI api = new DriveAPI("offline-drive-lookup", this, null);
        final List<URI> requests = new ArrayList<>();
        final ArrayDeque<String> pages = new ArrayDeque<>();

        void page(Map<String, ?> response) {
            pages.add(new Gson().toJson(response));
        }

        @Override public LowLevelHttpRequest buildRequest(String method, String url) {
            assertEquals("GET", method);
            var uri = URI.create(url);
            assertTrue(uri.getPath().equals("/drive/v3/files") || uri.getPath().equals("/drive/v3/files/root-id"));
            requests.add(uri);
            return new MockLowLevelHttpRequest(url) {
                @Override public LowLevelHttpResponse execute() {
                    return new MockLowLevelHttpResponse().setContentType("application/json")
                            .setContent(pages.removeFirst());
                }
            };
        }
    }
}
