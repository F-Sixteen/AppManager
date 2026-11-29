// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.muntashirakon.AppManager.servermanager;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class ShizukuServerStarterTest {
    @Test
    public void successMarkerCompletesStartupWait() throws Exception {
        ShizukuServerStarter.awaitServerStartup(
                input("Starting am_local_server...\nLocal server has started.\n"
                        + "Success! Server has started.\n"),
                1,
                TimeUnit.SECONDS);
    }

    @Test
    public void unrelatedOutputBeforeSuccessMarkerIsIgnored() throws Exception {
        ShizukuServerStarter.awaitServerStartup(
                input("uid=2000(shell)\nResolved Jar path: /data/am.jar\n"
                        + "Success! Server has started.\n"),
                1,
                TimeUnit.SECONDS);
    }

    @Test
    public void errorMarkerFailsStartupWait() {
        try {
            ShizukuServerStarter.awaitServerStartup(
                    input("Error! Invalid characters in arguments.\n"),
                    1,
                    TimeUnit.SECONDS);
            fail("Expected an IOException");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Error!"));
        }
    }

    @Test
    public void missingSuccessMarkerFailsStartupWait() {
        try {
            ShizukuServerStarter.awaitServerStartup(
                    input("Starting am_local_server...\nLocal server has started.\n"),
                    1,
                    TimeUnit.SECONDS);
            fail("Expected an IOException");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Success!"));
        }
    }

    @Test
    public void startupWaitTimesOutWithoutOutput() {
        try {
            ShizukuServerStarter.awaitServerStartup(
                    new NeverEndingInputStream(),
                    10,
                    TimeUnit.MILLISECONDS);
            fail("Expected a SocketTimeoutException");
        } catch (SocketTimeoutException expected) {
            assertTrue(expected.getMessage().contains("Timed out"));
        } catch (IOException e) {
            fail("Expected a SocketTimeoutException, got " + e);
        }
    }

    private static ByteArrayInputStream input(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static final class NeverEndingInputStream extends InputStream {
        @Override
        public synchronized int read(byte[] bytes, int offset, int length) throws IOException {
            try {
                wait();
                return -1;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }

        @Override
        public int read() throws IOException {
            return read(new byte[1], 0, 1);
        }
    }
}
