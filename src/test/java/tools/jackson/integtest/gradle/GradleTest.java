package tools.jackson.integtest.gradle;

import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

public class GradleTest
{
    // Limit for the Gradle build, which normally takes a minute or two: below the
    // timeout of the CI job (15 minutes), which would cancel a stalled build
    // without showing any of its output
    private static final int TIMEOUT_MINS = 10;
    private static final int TIMEOUT_OUTPUT_LINES = 60;

    private static final String FAILURE_MARKER = "FAILURE: Build failed";

    /**
     * This test calls the Gradle build in 'src/test/resources/tools/jackson/integtest/gradle' which:
     * - Collects all entries from the latest Jackson BOM
     * - Checks the metadata of all the entries if they point back to the BOM
     * - If not, it fails which can mean one of the following:
     *   - .module file is missing completely (not configured in corresponding pom.xml?)
     *   - 'do_not_remove: published-with-gradle-metadata' comment missing in published POM
     *   - .module file is there but something is misconfigured
     * Gradle Metadata is published for most Jackson components for reasons described here:
     * <a href="https://blog.gradle.org/alignment-with-gradle-module-metadata">blog.gradle.org/alignment-with-gradle-module-metadata</a>
     */
    @Test
    public void testJacksonBomDependency(@TempDir File tempDir) throws Exception {
        copyToTestFolder(tempDir, "settings.gradle.kts");
        copyToTestFolder(tempDir, "build.gradle.kts");
        copyToTestFolder(tempDir, "gradle.properties");
        build(tempDir, ":checkMetadata");
    }

    private void copyToTestFolder(File testFolder, String fileName) throws IOException {
        URL resource = getClass().getResource(fileName);
        assertNotNull(resource, "Null resource '"+fileName+"', from `"+getClass()+"`");
        Files.copy(new File(resource.getFile()).toPath(),
                new File(testFolder, fileName).toPath());
    }

    private void build(File testFolder, String task) throws Exception {
        String fileName = "gradlew";
        URL resource = getClass().getResource(fileName);
        assertNotNull(resource, "Null resource '"+fileName+"', from `"+getClass()+"`");
        String gradlew = resource.getFile();
        Runtime.getRuntime().exec("chmod a+x " + gradlew).waitFor();
        // Output goes to a file, not a pipe, so that we can wait with a time limit.
        // "--info" makes Gradle log each download and each failed attempt, which
        // tells what a stalled build was waiting for.
        File outputFile = new File(testFolder, "gradle-output.log");
        ProcessBuilder bp = new ProcessBuilder(gradlew, task, "--info",
                "--project-dir", testFolder.getAbsolutePath());
        bp.redirectErrorStream(true);
        bp.redirectOutput(outputFile);
        Process process = bp.start();

        if (!process.waitFor(TIMEOUT_MINS, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            fail("Gradle build still running after " + TIMEOUT_MINS + " minutes; last output:\n"
                    + lastLines(read(outputFile), TIMEOUT_OUTPUT_LINES));
        }
        if (process.exitValue() != 0) {
            // Of all the "--info" output, only Gradle's own failure report
            String output = read(outputFile);
            fail(output.substring(Math.max(0, output.lastIndexOf(FAILURE_MARKER))).trim());
        }
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String lastLines(String str, int count) {
        String[] lines = str.trim().split("\n");
        return String.join("\n",
                Arrays.asList(lines).subList(Math.max(0, lines.length - count), lines.length));
    }
}
