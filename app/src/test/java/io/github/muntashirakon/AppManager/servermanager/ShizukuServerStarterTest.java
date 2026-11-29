// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.muntashirakon.AppManager.servermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class ShizukuServerStarterTest {
    @Test
    public void stdoutLinesAreCaptured() {
        ShizukuServerStarter.OutputCapture capture = new ShizukuServerStarter.OutputCapture();
        ShizukuServerStarter.pump(input("Starting am_local_server as 2000:2000...\n"
                + "Local server has started.\n"), "stdout", capture);
        String description = capture.describe();
        assertTrue(description.contains("Starting am_local_server"));
        assertTrue(description.contains("Local server has started."));
        assertNull(capture.firstError());
    }

    @Test
    public void stderrErrorMarkerIsCapturedAsFailure() {
        ShizukuServerStarter.OutputCapture capture = new ShizukuServerStarter.OutputCapture();
        ShizukuServerStarter.pump(input("Error! Could not start local server: Permission denied\n"),
                "stderr", capture);
        assertEquals("Error! Could not start local server: Permission denied",
                capture.firstError());
        assertTrue(capture.describe().contains("stderr: Error!"));
    }

    @Test
    public void captureKeepsOnlyRecentLines() {
        ShizukuServerStarter.OutputCapture capture = new ShizukuServerStarter.OutputCapture();
        int total = ShizukuServerStarter.MAX_CAPTURED_LINES + 5;
        StringBuilder output = new StringBuilder();
        for (int i = 0; i < total; ++i) {
            output.append("line-").append(i).append('\n');
        }
        ShizukuServerStarter.pump(input(output.toString()), "stdout", capture);
        String description = capture.describe();
        assertFalse(description.contains("line-0\n"));
        assertTrue(description.contains("line-" + (total - 1)));
    }

    @Test
    public void streamErrorsAreRecorded() {
        ShizukuServerStarter.OutputCapture capture = new ShizukuServerStarter.OutputCapture();
        ShizukuServerStarter.pump(new FailingInputStream(), "stdout", capture);
        assertTrue(capture.describe().contains("stream error"));
    }

    private static ByteArrayInputStream input(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static final class FailingInputStream extends InputStream {
        @Override
        public int read() throws IOException {
            throw new IOException("boom");
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            throw new IOException("boom");
        }
    }
}
