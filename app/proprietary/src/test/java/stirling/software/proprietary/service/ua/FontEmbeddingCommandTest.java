package stirling.software.proprietary.service.ua;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FontEmbeddingCommandTest {

    @TempDir Path workingDir;

    @Test
    @SuppressWarnings("unchecked")
    void commandPinsSaferAndWildcardPermits() throws Exception {
        Path input = workingDir.resolve("input.pdf");
        Path output = workingDir.resolve("output.pdf");
        Method command =
                FontEmbeddingService.class.getDeclaredMethod(
                        "command", Path.class, Path.class, Path.class);
        command.setAccessible(true);
        List<String> args = (List<String>) command.invoke(null, input, output, workingDir);

        String dir = workingDir.toAbsolutePath().toString();
        assertThat(args)
                .contains(
                        "-dSAFER",
                        "--permit-file-read=" + dir + "/*",
                        "--permit-file-write=" + dir + "/*")
                .noneMatch(
                        a ->
                                a.startsWith("-dNOSAFER")
                                        || a.startsWith("-dDELAYSAFER")
                                        || a.equals("--permit-file-read=" + dir)
                                        || a.equals("--permit-file-write=" + dir));
    }
}
