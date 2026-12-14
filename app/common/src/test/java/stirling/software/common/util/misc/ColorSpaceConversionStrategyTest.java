package stirling.software.common.util.misc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import stirling.software.common.model.ApplicationProperties;
import stirling.software.common.model.api.misc.ReplaceAndInvert;
import stirling.software.common.util.ProcessExecutor;
import stirling.software.common.util.ProcessExecutor.ProcessExecutorResult;
import stirling.software.common.util.TempFileManager;
import stirling.software.common.util.TempFileRegistry;
import stirling.software.common.web.InMemoryMultipartFile;

class ColorSpaceConversionStrategyTest {

    @TempDir Path tempDir;

    @Test
    void ghostscriptCommandRunsSaferWithBoundedThreads() throws Exception {
        ApplicationProperties properties = new ApplicationProperties();
        properties.getSystem().getTempFileManagement().setBaseTmpDir(tempDir.toString());
        TempFileManager tempFiles = new TempFileManager(new TempFileRegistry(), properties);
        InMemoryMultipartFile input =
                new InMemoryMultipartFile("file", "in.pdf", "application/pdf", new byte[] {1});
        ColorSpaceConversionStrategy strategy =
                new ColorSpaceConversionStrategy(
                        input, ReplaceAndInvert.COLOR_SPACE_CONVERSION, tempFiles);

        ProcessExecutor executor = mock(ProcessExecutor.class);
        when(executor.threadBudget()).thenReturn(2);
        ProcessExecutorResult result = mock(ProcessExecutorResult.class);
        when(result.getRc()).thenReturn(0);
        AtomicReference<List<String>> captured = new AtomicReference<>();
        when(executor.runCommandWithOutputHandling(anyList()))
                .thenAnswer(
                        inv -> {
                            List<String> command = inv.getArgument(0);
                            captured.set(List.copyOf(command));
                            String out =
                                    command.stream()
                                            .filter(a -> a.startsWith("-sOutputFile="))
                                            .findFirst()
                                            .orElseThrow();
                            Files.writeString(
                                    Path.of(out.substring("-sOutputFile=".length())), "cmyk");
                            return result;
                        });

        try (MockedStatic<ProcessExecutor> mocked = Mockito.mockStatic(ProcessExecutor.class)) {
            mocked.when(() -> ProcessExecutor.getInstance(ProcessExecutor.Processes.GHOSTSCRIPT))
                    .thenReturn(executor);
            strategy.replace();
        }

        assertThat(captured.get())
                .contains("-dSAFER", "-dNumRenderingThreads=2")
                .noneMatch(
                        a ->
                                a.startsWith("-dNOSAFER")
                                        || a.startsWith("-dDELAYSAFER")
                                        || (a.startsWith("--permit-file-") && !a.endsWith("/*")));
    }
}
