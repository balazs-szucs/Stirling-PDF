package stirling.software.proprietary.security.controller.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.jboss.resteasy.reactive.multipart.FileUpload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import stirling.software.common.web.HttpStatus;
import stirling.software.common.web.ResponseEntity;
import stirling.software.proprietary.security.service.DatabaseService;

class DatabaseControllerImportCleanupTest {

    @TempDir Path tempDir;

    @Test
    void importDeletesTemporaryUploadCopyOnSuccess() throws Exception {
        assertImportDeletesTemp(true);
    }

    @Test
    void importDeletesTemporaryUploadCopyOnFailure() throws Exception {
        assertImportDeletesTemp(false);
    }

    private void assertImportDeletesTemp(boolean succeeds) throws Exception {
        Path uploads = Files.createDirectories(tempDir.resolve("uploads"));
        Path uploadFile = Files.writeString(uploads.resolve("backup.sql"), "SELECT 1;");
        Path isolatedTmp = Files.createDirectories(tempDir.resolve("tmp"));

        FileUpload upload = mock(FileUpload.class);
        when(upload.name()).thenReturn("fileInput");
        when(upload.fileName()).thenReturn("backup.sql");
        when(upload.contentType()).thenReturn("application/sql");
        when(upload.size()).thenReturn(Files.size(uploadFile));
        when(upload.uploadedFile()).thenReturn(uploadFile);

        DatabaseService service = mock(DatabaseService.class);
        if (succeeds) {
            when(service.importDatabaseFromUI(any(Path.class))).thenReturn(true);
        } else {
            when(service.importDatabaseFromUI(any(Path.class)))
                    .thenThrow(new IOException("bad sql"));
        }
        DatabaseController controller = new DatabaseController(service);

        String previousTmp = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", isolatedTmp.toString());
        ResponseEntity<?> response;
        try {
            response = controller.importDatabase(upload);
        } finally {
            System.setProperty("java.io.tmpdir", previousTmp);
        }

        verify(service).importDatabaseFromUI(any(Path.class));
        assertThat(response.getStatusCode())
                .isEqualTo(succeeds ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR);
        try (var leftover = Files.list(isolatedTmp)) {
            assertThat(leftover).isEmpty();
        }
    }
}
