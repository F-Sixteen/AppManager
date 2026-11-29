// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.muntashirakon.AppManager.servermanager;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;

import androidx.annotation.NonNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.github.muntashirakon.AppManager.logs.Log;
import io.github.muntashirakon.AppManager.utils.ContextUtils;
import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;

/**
 * Starts the local server ({@code run_server}) as the shell user using Shizuku.
 * <p>
 * The executed command is exactly the one returned by
 * {@link ServerConfig#getServerRunnerCommand()} — the same command that is displayed in the
 * mode of operation screen and that users would otherwise have to run manually using
 * {@code rish} or an ADB shell (see {@link LocalServerManager#useAdbStartServer()}). Port and
 * token are therefore taken from the project's own configuration instead of any parallel
 * mechanism.
 * <p>
 * The process is started through the public binder API ({@code IShizukuService.newProcess()})
 * because {@link Shizuku}'s own process helper is not part of the public API since 13.1.
 */
public final class ShizukuServerStarter {
    private static final String TAG = ShizukuServerStarter.class.getSimpleName();

    /**
     * Marker printed by the server jar on successful startup. Also used by
     * {@link LocalServerManager} when the server is started over an ADB shell.
     */
    static final String SUCCESS_MARKER = "Success!";
    /** Marker printed by the server jar on startup failures. */
    static final String ERROR_MARKER = "Error!";

    private static final long SERVER_START_TIMEOUT_MINUTES = 1;
    private static final long SERVER_HEALTH_TIMEOUT_SECONDS = 30;
    private static final long SERVER_HEALTH_CHECK_INTERVAL_MILLIS = 500;

    private ShizukuServerStarter() {
    }

    /**
     * Whether Shizuku is currently running (binder alive) and the user has granted the
     * permission to use it.
     */
    public static boolean isShizukuAuthorized() {
        try {
            // pingBinder() returns false when the Shizuku app is not installed or not started;
            // checkSelfPermission() throws a RuntimeException when the service is unreachable.
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Starts the local server via Shizuku and waits until it accepts connections on the
     * configured local port.
     *
     * @throws IOException when the command failed, timed out or the server did not become
     *                     healthy within {@link #SERVER_HEALTH_TIMEOUT_SECONDS}
     */
    public static void startServerViaShizuku() throws IOException {
        String command = ServerConfig.getServerRunnerCommand();
        Log.d(TAG, "startServerViaShizuku: %s", command);
        IBinder binder = Shizuku.getBinder();
        if (binder == null || !binder.pingBinder()) {
            throw new IOException("Shizuku binder is not available.");
        }
        final IRemoteProcess remoteProcess;
        try {
            IShizukuService service = IShizukuService.Stub.asInterface(new ShizukuBinderWrapper(binder));
            remoteProcess = service.newProcess(command.split(" "), null, null);
        } catch (RemoteException | RuntimeException e) {
            throw new IOException("Could not start the local server via Shizuku.", e);
        }
        InputStream processOutputStream;
        try {
            processOutputStream = new ParcelFileDescriptor.AutoCloseInputStream(remoteProcess.getInputStream());
        } catch (RemoteException e) {
            destroyQuietly(remoteProcess);
            throw new IOException("Could not read the output of the local server process.", e);
        }
        try (InputStream inputStream = processOutputStream) {
            awaitServerStartup(inputStream, SERVER_START_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        } catch (IOException | RuntimeException e) {
            // Startup failed: make sure no half-started process is left behind. On success the
            // process must NOT be destroyed because the server keeps running inside it.
            destroyQuietly(remoteProcess);
            throw e;
        }
        // The server is started in the background (run_server forks). Wait until it actually
        // accepts connections, the same thing Ops does when reusing a running server.
        Context context = ContextUtils.getDeContext(ContextUtils.getContext());
        long deadline = SystemClock.elapsedRealtime()
                + TimeUnit.SECONDS.toMillis(SERVER_HEALTH_TIMEOUT_SECONDS);
        IOException lastError = null;
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                if (LocalServer.checkServerHealth(context)) {
                    return;
                }
            } catch (RuntimeException e) {
                lastError = new IOException(e);
            }
            SystemClock.sleep(SERVER_HEALTH_CHECK_INTERVAL_MILLIS);
        }
        if (lastError != null) {
            throw lastError;
        }
        throw new SocketTimeoutException("Local server did not become healthy within "
                + SERVER_HEALTH_TIMEOUT_SECONDS + " seconds.");
    }

    private static void destroyQuietly(@NonNull IRemoteProcess remoteProcess) {
        try {
            remoteProcess.destroy();
        } catch (RemoteException | RuntimeException ignored) {
        }
    }

    /**
     * Blocks until the given startup stream prints the success marker. Lines starting with the
     * error marker and a premature end of the stream are treated as failures.
     */
    static void awaitServerStartup(@NonNull InputStream inputStream, long timeout,
                                   @NonNull TimeUnit unit) throws IOException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean succeeded = new AtomicBoolean(false);
        AtomicReference<String> failure = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(inputStream))) {
                String line;
                while ((line = bufferedReader.readLine()) != null) {
                    Log.d(TAG, "SERVER: %s", line);
                    if (line.startsWith(SUCCESS_MARKER)) {
                        succeeded.set(true);
                        break;
                    } else if (line.startsWith(ERROR_MARKER)) {
                        failure.set(line);
                        break;
                    }
                }
            } catch (IOException e) {
                failure.set(e.getMessage() != null ? e.getMessage() : e.toString());
            } finally {
                latch.countDown();
            }
        }, TAG + "-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!latch.await(timeout, unit)) {
                throw new SocketTimeoutException("Timed out waiting for the local server to start.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the local server to start.", e);
        }
        if (!succeeded.get()) {
            throw new IOException(failure.get() != null
                    ? failure.get()
                    : "Local server did not report " + SUCCESS_MARKER);
        }
    }
}
